# Redis 第三阶段：分布式锁、Lua 与 Redisson

打开两个 Core 的日志，清掉同一道已发布题的详情缓存，同时发两个请求。你希望看到两个 200、两边合计一次 LOAD。现在试着解释一个看似矛盾的结果。**如果两边都打印了 LOCKED，为什么仍可能只查一次数据库？**

本章分三次动手。先用 redis-cli 演出一次误删锁，再给现有代码换上手写锁，最后把手写实现换成 Redisson 并观察看门狗续期。第六节的双实例实验可以在改代码前、手写版和 Redisson 版各做一次。时间有限时，先做完前六节再继续。

只改 `poj-core`。沿用第 15 篇的 Redis、JWT、MySQL、Eureka、RabbitMQ 和日志配置，不改表、不改 API、不改 Judge。所有命令适用于 Windows PowerShell 5.1 和 7。默认从 `E:\Projects\POJ\POJbackend` 开始。

## 一、先确定锁住哪一段代码

你现在的 ProblemDetailCache 有 256 把 ReentrantLock。8080 和 8081 是两个 JVM，即便题号都映射到第 233 把锁，它们访问的也是两块独立内存。两个请求都可能通过第二次 GET，分别查两条 SQL。如果本地同时启动更多实例，这个重复工作还会增加。

让两个实例向同一台 Redis、同一个数据库、同一个锁 Key 申请重建权。只锁住“再次检查 → 查库 → 写回缓存”这一段。

```text
                Core A                            Core B
第一次读         GET 详情为空                       GET 详情为空
竞争锁           获得 1001 的锁                     等待 1001 的锁
第二次读         GET 仍为空
重建             LOAD → 查题目和样例 → SET JSON
释放             解锁                               获得 1001 的锁
                                                  再 GET 命中，跳过 LOAD
                                                  解锁
```

所以两次获得锁完全合理。真正要数的是 LOAD。已经命中的题面、!MISS 负缓存都继续走原来的快速路径。不同题号使用不同的锁，去掉上一章的分段冲突。原有 Semaphore(4) 继续限制每个 Core 的回源并发，两实例总计仍可能同时回源八道不同的题。

| Key，假设题号为 1001 | 内容 | 谁负责操作 |
| --- | --- | --- |
| poj:problem:detail:v2:1001 | JSON、!MISS 或 !PUBLISHED | 原有 StringRedisTemplate |
| poj:lock:problem:manual:1001 | 本次加锁的随机标识 | 第四节手写版 |
| poj:lock:problem:redisson:1001 | 持有者与重入计数，Hash | 第七节 Redisson 版 |

后两行只选其一。切换版本时先停止两个旧 Core，再启动两个新 Core。不同前缀互不协调，共用同一前缀又会产生 String 和 Hash 类型冲突。本地实验按整组切换，不要混跑。

## 二、用 redis-cli 演一次锁的生命周期

先执行 `docker exec poj-redis redis-cli PING`，得到 PONG 后继续。沿用第 14 篇容器里的 REDISCLI_AUTH。以下只用独立实验 Key，A、B 代表两次不同的请求。

### 2.1 原子加锁

```powershell
$lab = 'poj:lab:lock16:owner'
docker exec poj-redis redis-cli DEL $lab
docker exec poj-redis redis-cli SET $lab A NX PX 5000
docker exec poj-redis redis-cli SET $lab B NX PX 5000
docker exec poj-redis redis-cli GET $lab
docker exec poj-redis redis-cli PTTL $lab
```

整段一起执行。第一次 SET 返回 OK，第二次通常显示空行，GET 仍是 A。PTTL 返回剩余毫秒数，-2 代表 Key 已不存在，-1 代表存在却没有过期时间。

- NX 要求这个 Key 不存在。Redis 执行这一条命令时同时判断和写入。两个客户端几乎同时发送命令，只有先执行的那个能在空 Key 上成功。
- PX 5000 表示租约为 5000 毫秒。持有者崩溃，无法执行 finally，Redis 仍可以让锁到期。若先 SETNX 再 EXPIRE，两条之间崩溃就可能留下永久锁。
- A 是这一次申请的标识。真实代码每次申请都生成新 UUID。只用 IP、端口或用户名可能被后来的同一进程或同一用户复用。

详见 [Redis SET 参数](https://redis.io/docs/latest/commands/set/)。锁是一份带期限的约定，所有竞争者都要遵守它。Redis 不会主动阻止某段 Java 代码绕过锁访问 MySQL。

### 2.2 为什么不能在 finally 直接 DEL

```powershell
docker exec poj-redis redis-cli DEL $lab
docker exec poj-redis redis-cli SET $lab A NX PX 1500
Start-Sleep -Seconds 2
docker exec poj-redis redis-cli SET $lab B NX PX 30000
docker exec poj-redis redis-cli GET $lab
```

现在 GET 应该看到 B。假设 A 刚从一次长时间暂停中恢复，它继续执行 finally。如果此刻执行 DEL，删掉的正是 B 的锁。第三个请求 C 又能进来，B 和 C 就同时在重建。

有人会想到先 GET，确认值等于 A 才 DEL。再想一下，A 在租约还剩 1 毫秒时 GET 到 A，随后线程被暂停。B 在过期后获得锁。A 恢复时执行已经决定好的 DEL，仍会误删。**要把检查和删除交给 Redis 一次执行。**

### 2.3 写第一个 Lua 脚本

保持在同一个 PowerShell 窗口运行。先重新布置 B 持锁的实验现场，避免阅读过程中上一个 Key 已经过期。

```powershell
$unlock = "if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end return 0"
docker exec poj-redis redis-cli SET $lab B PX 30000
docker exec poj-redis redis-cli EVAL $unlock 1 $lab A
docker exec poj-redis redis-cli GET $lab
docker exec poj-redis redis-cli EVAL $unlock 1 $lab B
docker exec poj-redis redis-cli PTTL $lab
```

从 SET 开始依次预期 OK、0、B、1、-2。先用 A 申请解锁，确认 B 还在。再由 B 本人释放。把脚本展开阅读。

```lua
if redis.call('GET', KEYS[1]) == ARGV[1] then
    return redis.call('DEL', KEYS[1])
end
return 0
```

| 写法 | 含义 |
| --- | --- |
| EVAL 脚本 1 Key token | 1 指后面有一个 Key，其余参数进入 ARGV |
| KEYS[1] | 第一个键名，Lua 数组通常从 1 开始 |
| ARGV[1] | 本次请求保存的所有者标识 |
| redis.call | 在 Redis 服务端调用命令，不再往返 Java |
| ==、then、end | 比较相等、进入分支、结束分支 |
| return | 返回整数删除数量，未持有就返回 0 |

Redis 执行脚本期间，其他客户端的命令不能插入 GET 和 DEL 之间。脚本必须短小，不要在里面做长循环。这里的原子执行也不提供 SQL 事务式的失败回滚，不能把 Java 查库过程放进去。参考 [Redis Lua 脚本原理](https://redis.io/docs/latest/develop/programmability/eval-intro/) 和 [Redis 锁的所有权与安全释放](https://redis.io/docs/latest/develop/clients/patterns/distributed-locks/)。

## 三、Java 接入方式

Java 文件路径都相对于 `poj-core/src/main/java/com/persimmon/pojbackend/`。业务代码只关心一个约定。

```java
Runnable release = rebuildLock.tryAcquire(id);
```

成功返回一个稍后能执行的解锁动作，没拿到返回 null，线程中断则抛出 InterruptedException。Runnable 在这里没有创建线程，调用 release.run() 就在当前线程同步执行。手写版把 key 和 token 保存在 lambda 中，Redisson 版保存 RLock 引用。这样后面换锁时只替换一个实现类，不必再改查询逻辑。

先把三种时间分清，否则很容易把等待 800ms 理解成 800ms 后锁失效。

| 时间 | 从何时开始 | 本章设置 |
| --- | --- | --- |
| 等待时间 waitTime | 竞争者尝试拿锁时 | 目标等待 800ms |
| 租期 leaseTime | 拿到锁时 | 手写版固定 5 秒 |
| 详情 TTL | 写入成功时 | 保留 1500～2100 秒 |

网络命令、连接建立和线程调度都可能让实际耗时超出目标等待时间。Gateway 还有自己的 3 秒超时。不要把任何一个参数直接当作整个 HTTP 请求的耗时上限。

## 四、第一版，用现有 StringRedisTemplate 手写锁

新建 `service/ProblemRebuildLock.java`。这一版不加 Maven 依赖。Java 21 支持文本块，可以直接把上面的 Lua 放入 Java 字符串。

```java
package com.persimmon.pojbackend.service;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

@Component
public class ProblemRebuildLock {
    private static final Logger log = LoggerFactory.getLogger(ProblemRebuildLock.class);
    private static final DefaultRedisScript<Long> RELEASE = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                return redis.call('DEL', KEYS[1])
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;

    public ProblemRebuildLock(StringRedisTemplate redis) {
        this.redis = redis;
    }

    // 成功时返回一段只释放本次锁的代码，失败返回 null。
    public Runnable tryAcquire(long id) throws InterruptedException {
        String key = "poj:lock:problem:manual:" + id;
        String token = UUID.randomUUID().toString();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(800);
        try {
            do {
                Boolean acquired = redis.opsForValue().setIfAbsent(
                        key, token, Duration.ofSeconds(5));
                if (Boolean.TRUE.equals(acquired)) {
                    return () -> release(key, token);
                }
                // 竞争失败后错开重试，避免循环空转。
                Thread.sleep(ThreadLocalRandom.current().nextInt(25, 51));
            } while (System.nanoTime() < deadline);
        } catch (DataAccessException ex) {
            // 网络超时时，服务端有可能已经成功写入。不要假定自己拿到了锁。
            log.warn("LOCK_ERROR problemId={} error={}", id, ex.getClass().getSimpleName());
        }
        return null;
    }

    private void release(String key, String token) {
        try {
            Long deleted = redis.execute(RELEASE, List.of(key), token);
            if (!Long.valueOf(1).equals(deleted)) {
                log.warn("LOCK_LOST key={}", key);
            }
        } catch (DataAccessException ex) {
            // 解锁失败不能掩盖原来的查询结果，固定 TTL 最终会释放锁。
            log.warn("UNLOCK_ERROR key={} error={}", key, ex.getClass().getSimpleName());
        }
    }
}
```

把代码和第二节逐行对上。

1. setIfAbsent 加 Duration 相当于一条带 NX 和过期时间的 SET。竞争失败就睡 25～50ms，再去尝试。随机等待让竞争者少一些同时重试。nanoTime 用来计算经过的时长，避免系统时钟校准影响等待期限。
2. `return () -> release(key, token)` 此刻并没有删除锁，等业务 finally 调用 run 才会执行。锁只需要持有者主动释放，申请失败的请求不会得到这个动作。
3. `List.of(key)` 传给 KEYS，后面的 token 传给 ARGV。StringRedisTemplate 对两边都使用字符串序列化。Long.class 对应 Lua 的整数返回值。Spring Data 默认优先尝试 EVALSHA，Redis 尚无这个脚本时再发 EVAL。复用同一个脚本对象可以避免重复计算脚本摘要。详见 [Spring Data Redis 脚本执行](https://docs.spring.io/spring-data/redis/reference/redis/scripting.html)。
4. 手写锁不可重入。同一线程再调用一次也会生成另一个 token。它没有续期机制，访问量大时反复 SET NX 也会产生很多请求。这正是后面要比较的地方。

## 五、接入现有 ProblemDetailCache.java

### 5.1 替换字段和构造器

删除 `java.util.concurrent.locks.ReentrantLock`、`java.util.concurrent.TimeUnit` 两个 import。保留 log、ABSENT、PUBLISHED。把从原来的 `private final ReentrantLock[] locks` 开始到构造器结束的整段换成下面这段，旧的初始化循环也一起移除。

```java
    private final Semaphore permits = new Semaphore(4);
    private final StringRedisTemplate redis;
    private final JsonMapper json;
    private final ProblemRebuildLock rebuildLock;

    public ProblemDetailCache(StringRedisTemplate redis, JsonMapper json,
                              ProblemRebuildLock rebuildLock) {
        this.redis = redis;
        this.json = json;
        this.rebuildLock = rebuildLock;
    }
```

### 5.2 替换整个 getOrLoad

```java
    public ProblemVO getOrLoad(long id, Supplier<ProblemVO> loader) {
        if (id <= 0) {
            throw notFound();
        }
        ProblemVO hit;
        try {
            hit = read(id);
        } catch (DataAccessException ex) {
            // Redis 已不可用，沿用第二阶段受 Semaphore 保护的回源。
            warn("GET", id, ex);
            return load(id, loader);
        }
        if (hit != null) {
            return hit;
        }

        Runnable release;
        try {
            release = rebuildLock.tryAcquire(id);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw busy();
        }

        if (release == null) {
            // 可能刚过等待期限，别人已经写好。再看一次，仍然没有就拒绝。
            try {
                hit = read(id);
            } catch (DataAccessException ex) {
                warn("LAST_GET", id, ex);
                throw busy();
            }
            if (hit != null) {
                return hit;
            }
            log.warn("LOCK_UNAVAILABLE problemId={}", id);
            throw busy();
        }

        try {
            log.debug("LOCKED problemId={}", id);
            try {
                hit = read(id); // 等待过程中，另一个实例可能已经重建完毕。
            } catch (DataAccessException ex) {
                warn("RECHECK", id, ex);
                return load(id, loader);
            }
            if (hit != null) {
                return hit;
            }
            return rebuild(id, loader);
        } finally {
            release.run(); // 404、503、数据库异常和正常返回都会经过这里。
        }
    }
```

其余方法全部保留，包括 read、load、rebuild、rememberMissing、markPublished 和 warn。ProblemService 的 afterCommit 也不变。

| 异常位置 | 处理方式及原因 |
| --- | --- |
| 第一次 GET 抛 Redis 数据访问异常 | 走原来的 load，仍有 4 个本地许可保护，不写缓存 |
| 竞争超时或申请锁遇到已捕获的 Redis 异常 | 最后读一次。有 JSON 就返回，!MISS 继续 404，其余未命中返回 503，避免所有等待者一起冲向数据库 |
| 等到锁之后发现别人已写 !MISS | read 抛出 404，finally 仍解锁 |
| 拿到锁后第二次读失败 | 只执行受限回源，不再尝试写入，最后仍尝试解锁 |
| 回源抛数据库异常 | 原样向外传播，释放许可和锁，不重复执行 loader |

尤其不要用一个很大的 catch 把锁操作和业务查询全包起来。MyBatis 的异常也可能属于 DataAccessException，如果误当作 Redis 故障再查一次，会给本来就出问题的数据库增加压力。

**为什么第二阶段的 !PUBLISHED 不能删？** 这里锁住的只有普通详情的重建，管理员发布事务没有竞争这把锁。一个旧的查询仍然可能比发布回调更晚写入。保留负缓存 NX 和发布标记。即使解锁脚本永远不会误删别人的锁，一份过期租约也不能阻止旧线程继续执行 SET。这个区别在第九节还会用到。

## 六、双实例实验，同一题究竟查了几次库？

### 6.1 让两个请求有机会真正重叠

使用第 15 篇同样的本机延迟模拟。在 ProblemDetailCache.load 中的 LOAD 日志之后、return loader.get() 之前临时加入下面的代码。模拟的是拿到回源许可后数据库要花 300ms。此前已保留这段实验代码的同学不用再加一次。

```java
// 只用于双实例对照，完成两种锁的实验后删除。
try {
    Thread.sleep(300);
} catch (InterruptedException ex) {
    Thread.currentThread().interrupt();
    throw busy();
}
```

确认本机 MySQL、Redis、RabbitMQ、Eureka 已启动，关掉旧 Core。用后端根目录的一个窗口先打包一次。第七节切换 Redisson 后也要重新打包。

```powershell
Set-Location E:\Projects\POJ\POJbackend
mvn -pl poj-core -DskipTests package
```

BUILD SUCCESS 后分别在两个新窗口中运行下面两段。工作目录切换到模块目录，以便读取 .env 和上一级的本地配置。此处沿用第 15 篇的 8080 和 8081，直连两个 Core，不经过 Gateway。

```powershell
Set-Location E:\Projects\POJ\POJbackend\poj-core
java -jar .\target\poj-core-0.0.1-SNAPSHOT.jar --server.port=8080
```

```powershell
Set-Location E:\Projects\POJ\POJbackend\poj-core
java -jar .\target\poj-core-0.0.1-SNAPSHOT.jar --server.port=8081
```

### 6.2 在另一个窗口获取同一个已发布题号

```powershell
$base = 'http://127.0.0.1:8080'
$cred = Get-Credential -Message '输入本地 POJ 测试账号和密码'
try {
    $body = @{ username = $cred.UserName; password = $cred.GetNetworkCredential().Password } | ConvertTo-Json -Compress
    $login = Invoke-RestMethod -Method Post -Uri "$base/api/auth/login" -ContentType 'application/json; charset=utf-8' -Body ([Text.Encoding]::UTF8.GetBytes($body)) -ErrorAction Stop
    if (-not $login.accessToken) { throw '缺少 accessToken' }
    $headers = @{ Authorization = "Bearer $($login.accessToken)" }
} finally {
    Remove-Variable cred, body, login -ErrorAction SilentlyContinue
}
$page = Invoke-RestMethod -Uri "$base/api/problems?page=1&size=1" -Headers $headers -ErrorAction Stop
if (-not $page.records.Count) { throw '请先发布一道测试题' }
$problemId = [long]$page.records[0].id
$key = "poj:problem:detail:v2:$problemId"
Add-Type -AssemblyName System.Net.Http
$handler = [System.Net.Http.HttpClientHandler]::new()
$handler.UseProxy = $false
$client = [System.Net.Http.HttpClient]::new($handler)
$client.Timeout = [TimeSpan]::FromSeconds(10)
$client.DefaultRequestHeaders.Add('Authorization', $headers.Authorization)
```

### 6.3 发送两次并发访问

```powershell
function Invoke-PojLockPair {
    # 只清理题面副本，切勿删除其他请求正在持有的锁。
    docker exec poj-redis redis-cli DEL $key | Out-Null
    if ($LASTEXITCODE -ne 0) { throw '无法清理测试缓存' }
    $pending = foreach ($port in 8080, 8081) {
        $url = "http://127.0.0.1:$port/api/problems/$problemId"
        [pscustomobject]@{ Port = $port; Task = $client.GetAsync($url) }
    }
    foreach ($item in $pending) {
        $reply = $item.Task.GetAwaiter().GetResult()
        try {
            [pscustomobject]@{ Port = $item.Port; HTTP = [int]$reply.StatusCode }
        } finally {
            $reply.Dispose()
        }
    }
}
Invoke-PojLockPair
```

两个 GetAsync 都发出后才等待结果。第一次访问可能包含 JVM 预热、连接初始化等开销，可再运行一次 `Invoke-PojLockPair`，按单轮查看两个窗口里同一题号的日志。现有 application.yml 已为 ProblemDetailCache 和两个 Mapper 开启 DEBUG。ProblemRebuildLock 的告警默认可见。

| 实现 | 两个实例合计的 LOAD | 相关 SELECT | 为什么 |
| --- | --- | --- | --- |
| 第 15 篇本地锁 | 请求重叠时可能 2 次 | 4 条 | 两个 JVM 各自重建 |
| 手写 Redis 锁 | 正常 1 次 | 2 条 | 后获得锁者重新读取 |
| Redisson 锁 | 正常 1 次 | 2 条 | 同样复用先写好的 JSON |

两边都返回 200 才算正常。如果后一个请求来得晚，可能直接 HIT，连 LOCKED 都没有。若总是两次 LOAD，先看两个实例是否使用同版程序、相同 Redis 地址、数据库编号、Key 前缀，再查 LOCK_LOST、GET failed 和 SET failed。正常释放后检查锁。

```powershell
docker exec poj-redis redis-cli PTTL "poj:lock:problem:manual:$problemId"
docker exec poj-redis redis-cli TTL $key
```

第一行通常是 -2，第二行还有几千或一千多秒的正数。锁和题面有各自的生命周期。

### 6.4 可选，确认拿不到锁时不会直接查库

只在手写版、本机无人访问该测试题时执行。让一个模拟持有者暂时占用该题的锁。若 SET 没有返回 OK，等现有请求完成后再试，不要强制解锁。

```powershell
$manualKey = "poj:lock:problem:manual:$problemId"
$held = docker exec poj-redis redis-cli --raw SET $manualKey lab-holder NX PX 5000
if ($held -ne 'OK') { throw '测试锁被占用，停止本次实验' }
Invoke-PojLockPair
Start-Sleep -Seconds 6
Invoke-PojLockPair
```

第一轮没有人填充详情，通常两个 503、零次 LOAD。第二轮租约到期，恢复两个 200、一次 LOAD。这里用 redis-cli 写的是手写版字符串锁，切换 Redisson 后不要对它的 Hash Key 执行同样的 SET。

## 七、第二版，换成 Redisson

手写版已经解决了基本的抢锁和安全释放，但如果查库用了 7 秒，5 秒后锁已经过期。简单地把租期改成 5 分钟，又会让进程崩溃后其他请求长时间拿不到锁。我们希望进程健康且仍持锁时可以续期，进程退出后租约能自然结束。

### 7.1 添加一个依赖

先停止两个 Core。在 `poj-core/pom.xml` 的普通 dependencies 中加入下列依赖，保留 spring-boot-starter-data-redis。本章固定使用 [org.redisson:redisson:4.3.0](https://central.sonatype.com/artifact/org.redisson/redisson/4.3.0)。在 IDEA 重新加载 Maven。

```xml
<dependency>
    <groupId>org.redisson</groupId>
    <artifactId>redisson</artifactId>
    <version>4.3.0</version>
</dependency>
```

这里选 Redisson 核心包，手动创建客户端，避免额外的 Starter 改动现有 Spring Data Redis 自动配置。代价是每个 Core 进程同时运行两个 Redis 客户端。原有 Lettuce 和 StringRedisTemplate 继续处理题面，Redisson 负责锁，各有自己的连接资源。不要在每次请求里 Redisson.create。

### 7.2 新建 config/ProblemLockConfig.java

```java
package com.persimmon.pojbackend.config;

import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class ProblemLockConfig {
    @Bean(destroyMethod = "shutdown")
    public RedissonClient redissonClient(
            @Value("${spring.data.redis.host}") String host,
            @Value("${spring.data.redis.port}") int port,
            @Value("${spring.data.redis.database}") int database,
            @Value("${spring.data.redis.password}") String password) {
        Config config = new Config();
        config.setPassword(password);
        config.setLazyInitialization(true);
        config.setLockWatchdogTimeout(30_000L);
        config.useSingleServer()
                .setAddress("redis://" + host + ":" + port)
                .setDatabase(database)
                .setConnectTimeout(500)
                .setTimeout(500)
                .setRetryAttempts(0)
                .setConnectionMinimumIdleSize(1)
                .setConnectionPoolSize(8)
                .setSubscriptionConnectionMinimumIdleSize(1)
                .setSubscriptionConnectionPoolSize(4);
        return Redisson.create(config);
    }
}
```

读取当前 application.yml 已经存在的四个属性，password 最终仍来自 redis-local.properties。无需复制密码，也不要输出完整配置。地址为本机单节点，客户端连接参数按本机学习环境设置。

- lazyInitialization 让客户端推迟实际连接，方便沿用第一次 GET 失败时的降级。两个客户端建立连接的时机和异常类型可能不同。
- 连接超时与命令超时各配 500ms，禁用额外的发送重试。这里的 retryAttempts 和业务等待锁是不同层次。一个控制发送失败后的尝试，另一个控制锁被占用时的等待。
- 普通连接池处理命令，订阅连接用于接收锁释放的消息。池大小是学习环境的起点。高并发下需要根据实际负载调整。
- Spring 关闭容器时执行 shutdown 释放线程和连接。看门狗超时显式写成 30 秒，便于下一节对照。详见 [Redisson 配置说明](https://redisson.pro/docs/configuration/)。

### 7.3 完整替换 service/ProblemRebuildLock.java

覆盖第四节的同名类，不要保留两个同名 Bean。第五节的 ProblemDetailCache 无需再改。

```java
package com.persimmon.pojbackend.service;

import java.util.concurrent.TimeUnit;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class ProblemRebuildLock {
    private static final Logger log = LoggerFactory.getLogger(ProblemRebuildLock.class);
    private final RedissonClient client;

    public ProblemRebuildLock(RedissonClient client) {
        this.client = client;
    }

    public Runnable tryAcquire(long id) throws InterruptedException {
        RLock lock = client.getLock("poj:lock:problem:redisson:" + id);
        try {
            // 两参数重载只指定等待时间。获得锁后由看门狗续期。
            if (!lock.tryLock(800, TimeUnit.MILLISECONDS)) {
                return null;
            }
            return () -> release(lock, id);
        } catch (RedisException ex) {
            log.warn("LOCK_ERROR problemId={} error={}", id, ex.getClass().getSimpleName());
            return null;
        }
    }

    private void release(RLock lock, long id) {
        try {
            lock.unlock();
        } catch (IllegalMonitorStateException ex) {
            // 可能已失去所有权。绝不能强行删除当前持有者的锁。
            log.warn("LOCK_LOST problemId={}", id);
        } catch (RedisException ex) {
            log.warn("UNLOCK_ERROR problemId={} error={}", id, ex.getClass().getSimpleName());
        }
    }
}
```

重新执行第六节的打包与双实例启动命令，等两边都就绪，在之前的请求窗口执行 `Invoke-PojLockPair`。JWT 过期时先释放旧 client，再重新执行 6.2。此次检查的是新 Key。

```powershell
docker exec poj-redis redis-cli PTTL "poj:lock:problem:redisson:$problemId"
```

正常结束仍为 -2。做完对照后，删除第六节临时的 Thread.sleep(300)。下面的看门狗实验有独立的计时逻辑。

### 7.4 RLock 帮我们做了哪些事？

调用 getLock 只是拿到本地的锁对象，tryLock 才真正开始竞争。可以结合 [4.3.0 的 RedissonLock 源码](https://github.com/redisson/redisson/blob/redisson-4.3.0/redisson/src/main/java/org/redisson/RedissonLock.java) 阅读下面这段简化流程。

1. 加锁脚本检查 Key 是否为空，或者当前持有者是否已经拥有它。持有者信息包含客户端身份和线程身份。符合条件时，用 Hash 字段记录持有次数，并设置过期时间。
2. 同一持有者再次进入，计数从 1 变成 2。这就是可重入。第一次 unlock 只让计数回到 1，第二次才真正释放。每次成功加锁都要配对解锁。
3. 其他线程竞争失败时，普通 RLock 可以通过订阅释放通知和剩余 TTL 安排重试。收到通知意味着可以再次竞争，不代表锁已经归自己。最终仍由 Redis 决定谁取得锁。
4. 解锁脚本检查所有权，减少计数，释放时通知等待者。业务代码直接调用 unlock，捕获 IllegalMonitorStateException。不用先检查 isLocked，它只能告诉你有没有人拿锁。即使先检查 isHeldByCurrentThread，检查和实际释放之间也可能失去所有权。

当前 Spring MVC 请求里，拿锁、查询和 finally 在同一线程执行。如果以后把重建挪进异步线程，不能把 release 随意传给另一个线程执行。手写版按 token 校验，RLock 还有线程所有权约束。

## 八、看门狗实验，亲眼观察 TTL 回升

下面两行只有一个参数的差别，但行为不同。

```java
lock.tryLock(1, 4, TimeUnit.SECONDS); // 最多等 1 秒，持有期固定为 4 秒。
lock.tryLock(1, TimeUnit.SECONDS);    // 最多等 1 秒，未指定固定租期，启用看门狗。
```

指定正数租期时，到点锁就会失效。没有指定固定租期时，Redisson 在客户端后台为仍持有的锁周期性续期。30 秒配置下通常能在约 10 秒的量级看到续期，具体调度时间可能波动。看门狗只知道客户端还在维护持锁记录，无法判断业务逻辑是否已经卡死。**忘记 unlock 时，活着的客户端可能不断续期。** 参考 [Redisson 锁与看门狗](https://redisson.pro/docs/data-and-services/locks-and-synchronizers/)。

### 8.1 新建临时的 service/LockLab.java

不需要开放 HTTP 实验接口。用 Profile 控制一个启动任务，只在主动启用 lock-lab 时执行一次。它会让启动完成时间延后约 42 秒，普通启动不运行。

```java
package com.persimmon.pojbackend.service;

import java.util.concurrent.TimeUnit;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile("lock-lab")
public class LockLab {
    @Bean
    ApplicationRunner observeLease(RedissonClient client) {
        return args -> {
            // 使用不同的实验 Key，不影响题目详情请求。
            observe(client.getLock("poj:lab:lease:fixed"), false);
            observe(client.getLock("poj:lab:lease:auto"), true);
        };
    }

    private void observe(RLock lock, boolean auto) throws InterruptedException {
        boolean acquired = auto
                ? lock.tryLock(1, TimeUnit.SECONDS)
                : lock.tryLock(1, 4, TimeUnit.SECONDS);
        if (!acquired) {
            throw new IllegalStateException("实验锁被占用，请只启动一个 lock-lab");
        }
        try {
            // 自动续期组持有 36 秒，超过配置的 30 秒。
            int rounds = auto ? 12 : 2;
            for (int i = 0; i <= rounds; i++) {
                System.out.printf("%s t=%ds ttl=%dms owner=%s%n",
                        lock.getName(), i * 3, lock.remainTimeToLive(),
                        lock.isHeldByCurrentThread());
                if (i < rounds) {
                    Thread.sleep(3000);
                }
            }
        } finally {
            try {
                lock.unlock();
            } catch (IllegalMonitorStateException ex) {
                System.out.println(lock.getName() + " 已失去所有权，不能再解锁");
            }
        }
    }
}
```

### 8.2 观察两组数据

停止之前的双实例，重新打包，启动一个实验进程。不要把这个 Profile 同时用在两个实例上。

```powershell
Set-Location E:\Projects\POJ\POJbackend
mvn -pl poj-core -DskipTests package
Set-Location .\poj-core
java -jar .\target\poj-core-0.0.1-SNAPSHOT.jar --spring.profiles.active=lock-lab --server.port=8080
```

| 采样时间 | 固定 4 秒组 | 自动续期组 |
| --- | --- | --- |
| 0 秒 | 接近 4000ms | 接近 30000ms |
| 3 秒 | 接近 1000ms | 接近 27000ms |
| 6 秒 | -2，owner=false | 一般仍持有 |
| 约 12 秒 | 实验已经结束 | TTL 通常比第 9 秒大 |
| 36 秒 | 已结束 | 通常 owner=true，随后 finally 解锁 |

两组依次运行，分别从 0 开始计时。固定组最后的“已失去所有权”是刻意观察的现象。自动组即使当前业务线程在 sleep，客户端其他线程仍能续期。趁自动组还在运行，在另一个窗口观察它的 Redis 类型和字段。

```powershell
docker exec poj-redis redis-cli TYPE poj:lab:lease:auto
docker exec poj-redis redis-cli HGETALL poj:lab:lease:auto
docker exec poj-redis redis-cli PTTL poj:lab:lease:auto
```

预期看到 hash、一个持有者字段和计数 1。等实验结束再查 PTTL 应为 -2。如果 TYPE 显示 none，先确认自动组是否已开始或结束。别对 Hash 使用 GET，也不要手动修改它的计数。

## 九、最后划清可靠性边界

假设 A 拿到锁后整个 JVM 暂停了 40 秒。与 Thread.sleep 不同，这次负责续期的线程也暂停了。Redis 让租约到期，B 拿锁并完成一次重建。A 恢复以后不会自动停在原地，它仍可能继续向缓存写数据。安全解锁能防止 A 删掉 B 的锁，却无法撤销 A 已经执行的业务代码。

因此本章目标是正常运行时减少跨实例重复查询。Redis 不可用时仍可走受限回源，长暂停、网络分区、Redis 重启或切换期间可能重复重建。当前已发布题目不可编辑，重复读取相同公开数据通常可以接受。将来允许修改已发布内容时，需要额外做版本校验，防止旧结果覆盖新结果。需要严格排他写入的业务还要让数据存储端验证请求是否过时，例如使用单调递增的隔离令牌并由写入端拒绝旧令牌。随机 UUID 只能验证身份，不能判断两个写入谁更新。

这也解释了为什么本章不改判题领取。判题任务继续用 MySQL 条件更新、claim token 和结果幂等校验来约束状态变更。不要为了使用新技术就把这些保护移除。

### 收尾检查

1. 临时的 LockLab 可以删除，也可以留着 Profile。日常启动去掉 lock-lab。确认移除了第六节的慢查询模拟，恢复正常启动前重新打包。
2. 保留第七节 Redisson 版 ProblemRebuildLock、ProblemLockConfig、依赖和第五节查询逻辑。不要同时保留两套正在工作的锁。
3. 在请求窗口执行下列命令释放测试客户端。实验用的锁都有有效期，无需清空 Redis。测试结束后关掉临时 Mapper DEBUG 日志。

```powershell
$client.Dispose()
Remove-Variable client, handler, headers -ErrorAction SilentlyContinue
```

最后试着不看代码回答开头的问题。如果两个 Core 各打印一次 LOCKED，只有一个打印 LOAD，另一个打印 HIT，说明第二个请求获得锁以后确实又检查了缓存。**锁负责决定谁先进入，第二次读取才决定后面的人还要不要查库。**
