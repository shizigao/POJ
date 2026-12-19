# Redis 第二阶段：缓存穿透、击穿、雪崩与数据一致性

上一章你已经验证过，连续打开同一题三次，第二次、第三次能直接命中。现在换个问法。**如果三次请求同时到达，第一条 SQL 还没执行完，后面两次能命中吗？** 先想一下，再把这一章的实验跑一遍。

本章只改 `poj-core` 的两个 Java 文件，沿用现有依赖、Redis 容器、MySQL 和日志配置。先在单实例观察效果，再讨论多个 Core 之间还差什么。分布式锁放在下一章。本章先用 JDK 的锁，方便分清线程之间和进程之间分别发生了什么。

## 一、用四个例子区分问题

“回源”在这里指 Redis 没给出答案，Core 调用 `loadPublicDetail` 去 MySQL 查询。

| 请求场景 | 在第一阶段会发生什么 | 本章的处理 | 观察依据 |
| --- | --- | --- | --- |
| 反复请求尚未发布的 1001 | 每次查题目，抛出 404，永远走不到 SET。缓存穿透 | 短期保存“没有公开详情” | 三次 404，通常只有一次题目 SELECT |
| 1002 很热门，刚好过期，多个请求一起到达 | 多个线程一起重建同一份数据。缓存击穿 | 本地分段锁，拿锁后再读一次 | 同一 Core 通常只有一次 LOAD |
| 一批题同时过期，或整个 Redis 下线 | 大量不同题号一起回源。缓存雪崩 | 随机分散过期时间，限制并发回源 | 比较 TTL，观察过载时的 503 |
| 1001 已发布，用户仍读到旧的 404 | 数据库和缓存给出不同答案 | 提交后写发布标记，旧的负缓存只能在 Key 不存在时写入 | 分别模拟旧读先写、旧读后写 |

要区分**一次回源**和**一条 SQL**。已发布题目的一次回源要查 problem 和 problem_test_case 两张表。草稿或不存在的题在第一条 SQL 后就被 requireProblem 拦下。不要把两条 SQL 当成两次重建。

## 二、先把状态设计清楚

### 2.1 穿透和负缓存

第一阶段的 Supplier 在查不到题目时直接抛出 ResponseStatusException。我们只处理这个公开查询明确返回的 404，保存一个短字符串 `!MISS`，称为负缓存。命中它时继续给前端 404。数据库超时、权限错误、程序异常都不能当成题目不存在，否则一次短暂故障就会让正常题目突然消失。

负缓存设为 15～30 秒，公开详情设为 1500～2100 秒。这些都是便于观察的起始值。不存在的 ID 可能很快变成新题，负缓存要短。正常题目发布后目前不能修改，可以保留得久一些。随机数只在写入时生成，读取不续期。

负缓存能挡住重复查询同一个不存在的 ID。每次换一个新 ID 仍会查库，还会消耗 Redis 空间。因此先挡掉非正数，再用后面的并发上限保护数据库。将来可结合用户限流。当题库非常大、随机无效查询很多时，可以再评估布隆过滤器，它需要维护新增题目的同步和重建，本章暂不引入。

### 2.2 为什么给发布操作留一个特殊值

先想象把负缓存直接加到上一章的 DEL 方案。

```text
时刻    读请求 A                               管理员 B
t1      GET 未命中
t2      SELECT 发现仍是草稿，准备写 !MISS
t3                                             发布并提交 MySQL
t4                                             DEL 成功
t5      SET !MISS，旧的 404 又出现了
t6      另一个用户 GET 得到 !MISS
```

即便 t5 改成 SET NX 也不够，因为 DEL 后 Key 恰好不存在，NX 条件成立。我们利用 POJ 当前只允许从草稿变成已发布、已发布不可再编辑的特点，把 t4 改成 SET 一个短期标记 `!PUBLISHED`。它占住这个 Key，告诉读取方“请重新取正文”。它本身不能直接返回给用户。

| Redis 中的内容 | Java 怎么解释 | 下一步 |
| --- | --- | --- |
| Key 不存在 | 未知 | 尝试重建 |
| !MISS | 最近查过，未找到公开详情 | 返回 404 |
| !PUBLISHED | 发布已提交，暂时还没有正文 | 尝试重建 |
| 合法的 ProblemVO JSON | 有公开详情 | 直接返回 |
| 无法解析的内容 | 不可信的缓存副本 | 回源，成功后用正文覆盖 |

发布回调用普通 SET，负缓存写入用 SET NX 并带过期时间。Redis 执行同一 Key 上的这两条命令时总有先后。

- A 先写 !MISS，B 随后用 !PUBLISHED 覆盖它。
- B 先写 !PUBLISHED，A 的 NX 失败。如果另一个请求已经写入 JSON，NX 同样失败。
- 如果新读者先写入了正确 JSON，迟到的发布回调会把它换成标记。代价是多一次回源，用户不会因此拿到旧的 404。

把 EXISTS 和 SET 拆成两条命令会重新引入竞争窗口，两步之间发布线程仍能插进来。这里用 [Redis SET 的 NX 条件和过期参数](https://redis.io/docs/latest/commands/set/) 一步完成。标记保留 60 秒，给正常的在途读请求留足时间。**这是针对当前单向发布流程的最终一致性方案**。超过标记寿命的旧请求、Key 被提前淘汰、回调失败、提交后进程退出仍可能造成短暂不一致。已经在发布前查完库的 A 自己也可能返回一次 404。

换成 v2 前缀以便区分格式。实验期间先停掉所有运行旧代码的 Core，尤其不要让旧实例处理发布，它只会删除 v1。旧 Key 留给 TTL 清理即可。

## 三、并发回源要解决两个不同的问题

### 3.1 同一题，谁负责重建？

```text
线程 A    GET 空 → 拿到锁 → 再 GET 仍空 → 查库 → SET → 释放锁
线程 B    GET 空 → 等待锁 ──────────────────────────→ 拿到锁 → 再 GET 命中 → 返回
```

如果去掉第二次 GET，线程 B 虽然等了 A，仍会照着几百毫秒前的判断重新查库。这样只把重复查询排成了队。第一次 GET 也有用，它让正常命中完全不需要排队。

用固定的 256 把 ReentrantLock。题号对 256 取余决定使用哪把锁。1001 和 1257 都会落到 233，偶尔无关题目也会互相等待，但不会共用缓存内容，因为 Redis Key 仍包含完整题号。每个随机题号都创建一把锁会带来回收问题，用固定数组比较容易理解。等待最多 800ms，超时返回 503，避免无限占用 MVC 线程。

### 3.2 不同题，数据库能同时接多少？

即使每题只有一个线程查库，100 道不同题仍可能有 100 次并发回源。用一个 Semaphore 发放 4 个许可，每次真正执行 loader 前尝试取 1 个，执行结束在 finally 归还。拿不到就快速返回 503。Redis 故障也要经过这个入口。

这和判题 Worker 限制并行评测的原理相同。4 是实验值，限制的是**一个 Core 上公开题目详情正在执行的回源数量**。它不限制每秒请求数，也不覆盖其他 SQL。两个实例各有 4 个许可，总计可能达到 8。实际设置要结合数据库连接池、其他接口和 SQL 延迟。网关已有 503 熔断规则，实验先直连 8080，避免把 Gateway 的降级误当成 Core 的拒绝。

随机 TTL 只缓解成批写入的 Key 集中过期，对整个 Redis 宕机没有帮助。Redis 不可用时本章跳过本地锁，直接竞争回源许可，因为等待者也读不到重建结果。仍会付出 Redis 调用超时的代价，持续故障时还可加短时熔断和告警。

## 四、动手改代码

下列文件都在 `POJbackend/poj-core/src/main/java/com/persimmon/pojbackend/service/`。两份文件改完一起编译。无需新建表或修改 Controller、VO。保留之前的 DEBUG 配置做实验。

### 4.1 完整替换 ProblemDetailCache.java

先按 getOrLoad → read → load → rebuild 的顺序读代码。read 返回 null 表示需要回源，负缓存命中直接抛 404。Redis 连接错误单独处理，尤其要避免误捕获 MyBatis 的 DataAccessException。

```java
package com.persimmon.pojbackend.service;

import com.persimmon.pojbackend.vo.ProblemVO;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Component
public class ProblemDetailCache {
    private static final Logger log = LoggerFactory.getLogger(ProblemDetailCache.class);
    private static final String ABSENT = "!MISS";
    private static final String PUBLISHED = "!PUBLISHED";

    private final ReentrantLock[] locks = new ReentrantLock[256];
    private final Semaphore permits = new Semaphore(4);
    private final StringRedisTemplate redis;
    private final JsonMapper json;

    public ProblemDetailCache(StringRedisTemplate redis, JsonMapper json) {
        this.redis = redis;
        this.json = json;
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new ReentrantLock();
        }
    }

    private static String key(long id) {
        return "poj:problem:detail:v2:" + id;
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "题目不存在");
    }

    private static ResponseStatusException busy() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "题目查询繁忙，请稍后重试");
    }

    public ProblemVO getOrLoad(long id, Supplier<ProblemVO> loader) {
        if (id <= 0) {
            throw notFound();
        }
        ProblemVO hit;
        try {
            hit = read(id);
        } catch (DataAccessException ex) {
            warn("GET", id, ex);
            return load(id, loader); // Redis 故障，也必须限制回源。
        }
        if (hit != null) {
            return hit;
        }

        ReentrantLock lock = locks[(int) (id % locks.length)];
        try {
            if (!lock.tryLock(800, TimeUnit.MILLISECONDS)) {
                log.warn("LOCK_TIMEOUT problemId={}", id);
                throw busy();
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw busy();
        }

        // 只有成功拿到锁才进入这个 try，避免释放别人的锁。
        try {
            try {
                hit = read(id);
            } catch (DataAccessException ex) {
                warn("RECHECK", id, ex);
                return load(id, loader);
            }
            if (hit != null) {
                return hit;
            }
            return rebuild(id, loader);
        } finally {
            lock.unlock();
        }
    }

    private ProblemVO read(long id) {
        String raw = redis.opsForValue().get(key(id));
        if (raw == null || PUBLISHED.equals(raw)) {
            return null;
        }
        if (ABSENT.equals(raw)) {
            log.debug("NEG_HIT problemId={}", id);
            throw notFound();
        }
        try {
            ProblemVO value = json.readValue(raw, ProblemVO.class);
            if (value != null && Long.toString(id).equals(value.id())
                    && value.title() != null && value.statement() != null
                    && value.examples() != null) {
                log.debug("HIT problemId={}", id);
                return value;
            }
            log.warn("Invalid cached detail problemId={}", id);
        } catch (JacksonException ex) {
            warn("DECODE", id, ex);
        }
        return null;
    }

    // 所有回源分支共用一个并发上限。命中缓存不占用许可。
    private ProblemVO load(long id, Supplier<ProblemVO> loader) {
        if (!permits.tryAcquire()) {
            log.warn("LIMIT problemId={}", id);
            throw busy();
        }
        try {
            log.debug("LOAD problemId={}", id);
            return loader.get();
        } finally {
            permits.release();
        }
    }

    private ProblemVO rebuild(long id, Supplier<ProblemVO> loader) {
        ProblemVO result;
        try {
            result = load(id, loader);
        } catch (ResponseStatusException ex) {
            if (ex.getStatusCode().value() == 404) {
                rememberMissing(id);
            }
            throw ex; // 第一次 404 仍然返回给前端，503 等异常原样传播。
        }

        try {
            int seconds = ThreadLocalRandom.current().nextInt(1500, 2101);
            redis.opsForValue().set(key(id), json.writeValueAsString(result),
                    Duration.ofSeconds(seconds));
            log.debug("SET problemId={} ttl={}", id, seconds);
        } catch (DataAccessException | JacksonException ex) {
            warn("SET", id, ex);
        }
        return result;
    }

    private void rememberMissing(long id) {
        try {
            int seconds = ThreadLocalRandom.current().nextInt(15, 31);
            // 条件检查和带过期时间的写入由 Redis 一起执行。
            Boolean saved = redis.opsForValue().setIfAbsent(
                    key(id), ABSENT, Duration.ofSeconds(seconds));
            log.debug("NEG_SET problemId={} saved={}", id, saved);
        } catch (DataAccessException ex) {
            warn("NEG_SET", id, ex);
        }
    }

    // 事务已经提交。覆盖任何旧的负缓存，阻止迟到的 NX 写入。
    public void markPublished(long id) {
        try {
            redis.opsForValue().set(key(id), PUBLISHED, Duration.ofSeconds(60));
            log.debug("MARK problemId={}", id);
        } catch (DataAccessException ex) {
            warn("MARK", id, ex);
        }
    }

    private static void warn(String operation, long id, RuntimeException ex) {
        log.warn("Problem cache {} failed problemId={} error={}",
                operation, id, ex.getClass().getSimpleName());
    }
}
```

这里有三个容易写错的细节。

1. [tryLock](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/util/concurrent/locks/ReentrantLock.html) 可以等待一段时间。超时没有获得锁，不能执行 unlock。获得锁后即使第二次读抛出 404，也会经过 finally 释放锁。
2. [Semaphore.tryAcquire](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/util/concurrent/Semaphore.html) 采用立即尝试。许可只覆盖数据库调用，SET 期间同题锁还在，数据库许可已经归还。查询抛异常也不会泄漏许可。
3. [setIfAbsent](https://docs.spring.io/spring-data/redis/docs/current/api/org/springframework/data/redis/core/ValueOperations.html) 返回 false 说明已有值挡住负缓存，属于预期结果。损坏的字符串也可能挡住 NX，此时未发布题仍会回源，等旧 Key 到期即可。不要在 NX 失败后无条件 DEL，那可能删掉刚写好的题面。

### 4.2 修改 ProblemService.java

按下面三步做，保留现有事务相关 import。

1. 在 `updateDraft` 结尾删除 `evictAfterCommit(id);`，保留插入用例和事务注解。草稿改完仍是草稿，对外依然是 404。延迟执行的草稿回调如果恰好在发布回调后 DEL，还可能误删发布标记。
2. 删除文件末尾旧的 `private void evictAfterCommit(long id)` 整个方法及其注释。
3. 连同原来的 @Transactional 一起替换 publish 方法。现在只有发布需要发出通知，直接把回调放在发布方法内。

```java
    @Transactional
    public void publish(long id) {
        int changed = problems.update(null, Wrappers.<Problem>lambdaUpdate()
                .eq(Problem::getId, id)
                .eq(Problem::getStatus, DRAFT)
                .set(Problem::getStatus, PUBLISHED));

        if (changed == 0) {
            requireProblem(problems.selectById(id));
            return;
        }

        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        detailCache.markPublished(id);
                    }
                });
    }
```

保留 create、getPublicDetail、loadPublicDetail、requirePublished 原样。创建的草稿不能公开访问，即使有人事先查过这个 ID，原来的负缓存依然正确。发布前查不到和发布后查得到才是本次真正的可见性变化。重复发布沿用原来的幂等返回，不会主动补偿之前失败的 MARK。

回顾第一阶段的事务代理。方法体中注册回调，Spring 在 MySQL 提交成功后调用 afterCommit，回滚就跳过。回调与 MySQL 没有共同的原子提交保证。假设此时 Redis 写入失败，不能把已经发布的题当成数据库操作失败。本章记录告警并等待负缓存自然过期。需要可靠重试时，可以沿用 RabbitMQ 章节的 Outbox 思路，把发布事件和题目变更写入同一个数据库事务，再由后台重试。若未来引入下架、重新编辑，旧事件还需要版本控制和权威可见性校验，不能直接沿用当前标记方案。

## 五、实验准备

命令从 `E:\Projects\POJ\POJbackend` 执行，使用本机测试环境。启动 MySQL、RabbitMQ、Redis 和 Eureka，先只运行一个 Core。用两个 PowerShell 窗口，一个看日志，另一个发请求。无需启动 Judge。确认 application.yml 中现有 ProblemDetailCache、ProblemMapper、ProblemTestCaseMapper 三个日志级别为 DEBUG，实验后关掉，避免长期记录 SQL 参数。

```powershell
docker exec poj-redis redis-cli PING
mvn -pl poj-core -DskipTests compile
mvn -pl poj-core spring-boot:run
```

看到 PONG 和 BUILD SUCCESS 再继续。第二个窗口中使用以下脚本。普通账号可以做读实验，做发布实验需要管理员。脚本从已有题库取第一道已发布题号。请保证至少有一道题。

```powershell
$base = 'http://127.0.0.1:8080'
$cred = Get-Credential -Message '输入本地 POJ 测试账号和密码'
try {
    $body = @{ username = $cred.UserName; password = $cred.GetNetworkCredential().Password } | ConvertTo-Json -Compress
    $login = Invoke-RestMethod -Method Post -Uri "$base/api/auth/login" -ContentType 'application/json; charset=utf-8' -Body ([Text.Encoding]::UTF8.GetBytes($body)) -ErrorAction Stop
    if (-not $login.accessToken) { throw '登录响应缺少 accessToken' }
    $headers = @{ Authorization = "Bearer $($login.accessToken)" }
} finally {
    Remove-Variable cred, body, login -ErrorAction SilentlyContinue
}
$page = Invoke-RestMethod -Uri "$base/api/problems?page=1&size=10" -Headers $headers -ErrorAction Stop
if (-not $page.records.Count) { throw '请先发布一道测试题' }
$problemId = [long]$page.records[0].id
$prefix = 'poj:problem:detail:v2:'
$key = "$prefix$problemId"
```

为了让 404 和 503 也能正常统计，用 .NET HttpClient 发请求。先把一批异步请求发出去，再逐个等结果。如果在第一次循环中就等待每一个请求完成，测到的会是串行访问。以下兼容 Windows PowerShell 5.1 和 PowerShell 7，避免使用 SkipHttpErrorCheck。

```powershell
Add-Type -AssemblyName System.Net.Http
$handler = [System.Net.Http.HttpClientHandler]::new()
$handler.UseProxy = $false
$handler.MaxConnectionsPerServer = 16
$client = [System.Net.Http.HttpClient]::new($handler)
$client.Timeout = [TimeSpan]::FromSeconds(10)
$client.DefaultRequestHeaders.Add('Authorization', $headers.Authorization)

function Invoke-PojDetailBatch {
    param([long[]]$Ids)
    $pending = foreach ($n in $Ids) {
        [pscustomobject]@{
            Id = $n
            Task = $client.GetAsync("$base/api/problems/$n")
        }
    }
    foreach ($item in $pending) {
        $reply = $item.Task.GetAwaiter().GetResult()
        try {
            [pscustomobject]@{ Id = $item.Id; HTTP = [int]$reply.StatusCode }
        } finally {
            $reply.Dispose()
        }
    }
}
```

如果更换账号或 JWT 过期，先执行 `$client.Dispose()`，再从登录开始重新执行这两个代码块。实验期间关闭前端自动请求，防止干扰统计。

## 六、实验一，三次 404 到底查了几次库？

选一个本地不存在的正数 ID。下面的十进制数在 Java long 范围内。注意 PowerShell 变量不要叫 $PID，它是当前进程号。

```powershell
$missing = [long]900000001
$missingKey = "$prefix$missing"
docker exec poj-redis redis-cli DEL $missingKey
1..3 | ForEach-Object { Invoke-PojDetailBatch -Ids $missing }
docker exec poj-redis redis-cli --raw GET $missingKey
docker exec poj-redis redis-cli TTL $missingKey
```

外部看到三次 404。第一次 LOAD，查一次 problem，NEG_SET saved=true。第二、三次 NEG_HIT。GET 应读到 !MISS，TTL 为正且不超过 30。再手动缩短时间。

```powershell
docker exec poj-redis redis-cli EXPIRE $missingKey 2
Start-Sleep -Seconds 3
Invoke-PojDetailBatch -Ids $missing
Invoke-PojDetailBatch -Ids 0
```

过期后的正数题号重新出现 LOAD。0 同样返回 404，但方法开头就返回了，不查 Redis 或 MySQL。若前面 EXPIRE 返回 0，说明操作慢了，负缓存已经过期。

## 七、实验二，一道热点题同时收到八个请求

```powershell
docker exec poj-redis redis-cli DEL $key
$same = 1..8 | ForEach-Object { $problemId }
Invoke-PojDetailBatch -Ids $same | Group-Object HTTP | Select-Object Name, Count
docker exec poj-redis redis-cli TTL $key
```

预期在本机正常负载下有八次 200、一次 LOAD、一次 SET、七次 HIT。对照 Mapper 应只有两条相关 SELECT。HIT 可能来自第一次读，也可能来自锁内第二次读。一次 LOAD 本身不能证明真正发生过竞争，数据库太快时请求可能刚好错开。

**可选的慢查询模拟**。为了让锁等待和下一节的并发上限容易观察，在 load 方法中 `log.debug("LOAD problemId={}", id);` 之后、`return loader.get();` 之前临时插入以下代码。仅在本机实验时加，重启 Core 后重新执行本节 DEL 和八次请求。

```java
// 仅本机实验，模拟占用回源许可的耗时。完成第八节后删除。
try {
    Thread.sleep(300);
} catch (InterruptedException ex) {
    Thread.currentThread().interrupt();
    throw busy();
}
```

300ms 小于锁等待的 800ms。正常情况下八个请求共享这次重建的结果，不需要各等 300ms。若出现 LOCK_TIMEOUT，先看是否打了断点、Redis 延迟或数据库卡顿。不要让等待超时的线程绕过锁直接回源，否则压力最大时恰好失去保护。

## 八、实验三，多道题一起失效和 Redis 停机

### 8.1 比较不同 Key 的过期时间

```powershell
foreach ($row in $page.records) {
    $n = [long]$row.id
    $k = "$prefix$n"
    $null = docker exec poj-redis redis-cli DEL $k
    $null = Invoke-PojDetailBatch -Ids $n
    [pscustomobject]@{ Id = $n; TTL = (docker exec poj-redis redis-cli TTL $k) }
}
```

题库有多道题时，通常能看到不同的 TTL。看 SET 日志可知最初写入的精确秒数。nextInt 的第二个参数是排他上界，所以 2101 最大取到 2100。随机值允许相同，也不会把同一热点 Key 分成多份。只有一道题时，可以对同一题重复 DEL 和重建，观察每次 SET 的 TTL。

### 8.2 用八个不同题号占满四个许可

保留第七节 300ms 延迟，使用本地确定不存在的八个连续题号。它们对应不同的锁。逐个 DEL 模拟大量 Key 已同时失效的瞬间，随后一次并发发出。这里用未命中题号是为了不必真实发布八道题，取得许可的路径和公开题相同。

```powershell
$many = 900000011..900000018
foreach ($n in $many) {
    $null = docker exec poj-redis redis-cli DEL "$prefix$n"
}
Invoke-PojDetailBatch -Ids $many | Sort-Object Id
```

通常能观察到约四个 404 和四个 503。前者拿到许可，确实查过 MySQL。后者对应 LIMIT，没有执行 loader，也不会写入 !MISS。实际比例取决于请求重叠程度。若全是 404，检查延迟代码、客户端连接并发和日志时序。一次最多四个同时运行，**并不代表八个请求中只能有四个成功获得许可**。

### 8.3 可选，整个 Redis 不可用

确认本机没有其他实验依赖这个容器。以下命令会短暂停掉本地 poj-redis。停机时已发布题应仍能单独读取，并发请求依然受许可限制。

```powershell
try {
    docker stop poj-redis
    if ($LASTEXITCODE -ne 0) { throw '停止 Redis 失败' }
    Invoke-PojDetailBatch -Ids $problemId
    Invoke-PojDetailBatch -Ids $many
} finally {
    docker start poj-redis
}
```

稍等几秒，执行 `docker exec poj-redis redis-cli PING`，看到 PONG 后再读同一题两次，确认缓存恢复。离线时主要看 GET failed、LOAD 和 LIMIT。连接失败可能使请求错开，未必出现 503。**现在移除模拟延迟并重启 Core。**

## 九、实验四，让两个写操作交换顺序

### 9.1 不改业务数据，先验证 Redis 的行为

代理两个线程，手动控制 Redis 收到命令的先后顺序。PowerShell 中用单引号包住两个标记。这里用独立实验 Key，**不要向真实题目的 Key 注入负缓存**。

```powershell
$lab = 'poj:lab:redis15:race'
docker exec poj-redis redis-cli DEL $lab

# 旧方案。发布执行 DEL，迟到的旧查询仍能写入。
docker exec poj-redis redis-cli DEL $lab
docker exec poj-redis redis-cli SET $lab '!MISS' NX EX 30
docker exec poj-redis redis-cli GET $lab

# 新方案 A。沿用上一行的 !MISS，发布操作后执行。
docker exec poj-redis redis-cli SET $lab '!PUBLISHED' EX 60
docker exec poj-redis redis-cli GET $lab

# 新方案 B。先写发布标记，再模拟旧查询迟到。
docker exec poj-redis redis-cli SET $lab '!PUBLISHED' EX 60
docker exec poj-redis redis-cli SET $lab '!MISS' NX EX 30
docker exec poj-redis redis-cli GET $lab
docker exec poj-redis redis-cli DEL $lab
```

三个 GET 应依次得到 !MISS、!PUBLISHED、!PUBLISHED。最后一次 NX 没写进去，非交互模式下返回值可能显示为空行。这里验证的是 Redis 写入顺序，下面再验证 Spring 业务代码确实发出了相应命令。

### 9.2 用项目已有的管理员页面和接口验证

用管理员账号登录，先在前端新建一条测试草稿，至少准备一条公开样例和一条隐藏用例。也可以直接复用第 14 篇 7.2 的创建请求，执行到取得 created.id 就停。下一步会真的发布这道题，当前没有撤回接口，请只用本地测试草稿。确认前端不会自动请求这道题的普通详情。

```powershell
$draftId = [long](Read-Host '输入刚创建的草稿题号')
$draftKey = "$prefix$draftId"
$adminUrl = "$base/api/admin/problems/$draftId"
$draftInfo = Invoke-RestMethod -Uri $adminUrl -Headers $headers -ErrorAction Stop
if ($draftInfo.status -ne 'DRAFT') { throw '请选择测试草稿' }
Invoke-PojDetailBatch -Ids $draftId
docker exec poj-redis redis-cli GET $draftKey
```

第一次访问公开接口得到 404，GET 得到 !MISS。紧接着执行下面一段。

```powershell
Invoke-RestMethod -Method Post -Uri "$adminUrl/publish" -Headers $headers -ErrorAction Stop
docker exec poj-redis redis-cli GET $draftKey
Invoke-PojDetailBatch -Ids $draftId
Invoke-PojDetailBatch -Ids $draftId
docker exec poj-redis redis-cli --raw GET $draftKey
```

发布接口成功返回 204，紧随其后的 GET 应读到 !PUBLISHED。之后两次请求都是 200，第一次 LOAD 写回详情，第二次 HIT。最后检查 JSON 只有 examples，没有管理端 testCases 或任何隐藏用例。如果看到的第一个值已经是 JSON，查日志是否有其他访问先完成了重建。如果仍是 !MISS，检查 MARK 告警、当前调用的 Core 版本和 Key 前缀。

### 9.3 为什么仍然要学习分布式锁？

想做双实例实验时，保持两个 Core 使用相同的 Redis、同一版代码。按第 9 篇再启动 8081 的 Core。删除一个已发布题的缓存，同时请求两个实例。

```powershell
docker exec poj-redis redis-cli DEL $key
$a = $client.GetAsync("http://127.0.0.1:8080/api/problems/$problemId")
$b = $client.GetAsync("http://127.0.0.1:8081/api/problems/$problemId")
foreach ($task in @($a, $b)) {
    $response = $task.GetAwaiter().GetResult()
    try { [int]$response.StatusCode } finally { $response.Dispose() }
}
```

两边都可能打出 LOAD。也可能一个先完成，另一个碰巧读到缓存。需要放大窗口时可以临时在两个实例都加入第七节的延迟，结束后记得移除。两个 Java 进程没有共享同一把 ReentrantLock，因此本章只能合并同一实例内正常重建的请求。下一章再试着把重建权交给 Redis 协调。注意分布式锁解决的是谁可以重建，不能自动让 Redis 和 MySQL 一起提交。

## 十、收尾和自查

```powershell
$client.Dispose()
Remove-Variable headers, client, handler -ErrorAction SilentlyContinue
```

删除临时 sleep，关闭实验日志，确认 Redis 正常运行。实验 Key 都有过期时间，切勿清空整个数据库。第 14 篇里的 v1、固定 1800 秒、草稿不产生 Key、发布后立即查不到 Key 等验收条件已经改变。以这一篇的 v2 规则为准。

| 看到的现象 | 先看哪一步 |
| --- | --- |
| 连续三次 404，每次都 LOAD | 检查 NEG_SET 的 saved、Redis 连通性和 TTL，确认请求的是同一正数 ID |
| 八次请求里出现 503 | LOCK_TIMEOUT 表示等同一把锁超时，LIMIT 表示不同请求已占满回源许可。若经过 Gateway 还要区分熔断 |
| 出现 401 或 403 | 重新登录并重建 HttpClient，发布需要 ADMIN 角色 |
| 查询报错后正常题也持续返回 503 | 检查 unlock 和 release 是否放在各自的 finally 中 |
| Redis 恢复后仍有少量旧 404 | 查发布时是否 MARK 失败。旧负缓存到期后重新验证。缓存故障期间如果对发布立即可见有硬要求，应取消这类负缓存或回查权威状态 |

最后可以用三个问题检查自己是否理解了原理。为什么要在锁内再读一次？为什么保存 !MISS 用 NX，保存公开正文却可以覆盖？为什么同时部署两个 Core 以后，4 个许可不再是全系统上限？能结合日志用自己的话讲清楚这三点，就可以继续学习分布式锁了。
