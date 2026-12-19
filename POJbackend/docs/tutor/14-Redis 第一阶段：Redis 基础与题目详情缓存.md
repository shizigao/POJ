# Redis 第一阶段：Redis 基础与题目详情缓存

打开同一道已发布的题目，连续刷新三次。现在的 `ProblemService.getPublicDetail` 每次都要查题目、查样例，再调用你写的 `ProblemVO.toProblemVO`。假设没有并发、缓存初始为空、三次请求间没有过期，本章完成后，**三次请求合计只执行两条题目相关的 SELECT**。停掉 Redis，用户依然应该能打开题目。

建议分三次动手。先用命令行亲自读写 Redis，再把相同的命令映射到 Java，最后拿日志、HTTP 响应和 Redis 里的值互相验证。只改 Core 和本地配置，沿用原来的 MySQL 表、JWT 和前端。所有 PowerShell 窗口都从 `E:\Projects\POJ\POJbackend` 开始，兼容 Windows PowerShell 5.1 和 PowerShell 7。

## 一、先定好缓存里能放什么

假设你有两个 Core 实例，第一次打开题目时请求到了 8080，第二次到了 8081。用 Java 的 Map，两个进程各有一份数据。把同一份结果放进独立的 Redis 进程，两个 Core 就能通过同一个 Key 访问它。代价是每次命中也有一次网络往返和 JSON 解析。这里值得尝试，因为详情的两次查询和结果组装可以被许多用户复用。

| 现有入口 | 本章处理 | 原因 |
| --- | --- | --- |
| GET /api/problems/{id} | 按题号缓存 ProblemVO | 登录用户看到相同的题面和公开样例 |
| GET /api/problems | 保留分页 SQL | 一次发布可能改变很多页的内容 |
| GET /api/admin/problems/{id} | 保留 getAdminDetail 原有事务 | 包含隐藏用例、作者和状态 |
| 提交时的 requirePublished、内部判题领取 | 保留 MySQL 查询 | 提交资格和真实判题数据必须准确 |
| 管理员新建、编辑、发布 | 新建不写缓存，编辑和发布成功后删除对应 Key | 草稿没有公开详情 |

注意这里的“公开”是相对于管理员原始信息而言。项目的 `SecurityConfig` 仍要求登录，缓存命中也要先通过 JWT 校验。

给题号 1001 设计一个 Key，叫 `poj:problem:detail:v1:1001`。冒号只是便于阅读的字符，Redis 不会按冒号建立目录。`v1` 表示缓存格式版本，将来如果修改 VO 而无法兼容旧 JSON，可以换成 v2，让旧 Key 自然过期。值存整个 `ProblemVO` 的 JSON，包含字符串类型的 id 和 `examples`，绝不把 `AdminProblemVO` 或整张测试用例表放进去。

**为什么敢在命中时跳过数据库的状态检查？** 当前代码只允许 DRAFT → PUBLISHED，已发布题目不能再编辑，数据库自增 ID 正常不会复用。只要缓存由我们的公开查询写入，命中的就是已发布内容。这个前提非常重要。如果将来支持下架、删除、重新转草稿，或者加上比赛权限，必须重新评估读取时的可见性检查。直接改数据库也会绕过本章的失效逻辑。

## 二、在 Docker Desktop 启动 Redis

### 2.1 让容器和 Core 使用同一个本地密码

先在 **仓库根目录** `E:\Projects\POJ\.gitignore` 末尾添加一行，和 rabbit-local.properties 放一起。

```gitignore
/POJbackend/redis-local.properties
```

接下来在后端根目录执行。先检查忽略规则，再生成一次随机密码。文件已存在时沿用原值，避免重启时容器和 Core 使用不同的密码。

```powershell
Set-Location E:\Projects\POJ\POJbackend
git check-ignore -q -- redis-local.properties
if ($LASTEXITCODE -ne 0) { throw '请先检查仓库根目录 .gitignore' }

if (-not (Test-Path -LiteralPath .\redis-local.properties)) {
    $bytes = New-Object byte[] 24
    $rng = [Security.Cryptography.RandomNumberGenerator]::Create()
    try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
    $hex = [BitConverter]::ToString($bytes).Replace('-', '')
    Set-Content -LiteralPath .\redis-local.properties -Encoding ascii -Value "REDISCLI_AUTH=$hex"
    Remove-Variable bytes, hex
}
```

文件只有一行 `REDISCLI_AUTH=随机十六进制串`。这种简单格式同时适用于 Docker 的 env 文件和 Spring 的 properties 导入。redis-cli 能自动使用这个环境变量进行认证，Redis 服务端则需要显式设置 requirepass。使用本地独立密码，别复用数据库、JWT 或判题令牌。能管理 Docker 的人可以查看容器环境，以下做法只用于本机学习。

### 2.2 创建容器

先确认 Docker Desktop 使用 Linux 容器。下面的创建命令只运行一次，PowerShell 续行符是反引号，后面不要留空格。

```powershell
docker volume create poj-redis-data
docker run -d --name poj-redis `
  -p 127.0.0.1:6379:6379 `
  --env-file .\redis-local.properties `
  -v poj-redis-data:/data `
  redis:7.4-alpine sh -ec 'exec docker-entrypoint.sh redis-server --requirepass ${REDISCLI_AUTH:?missing_password} --appendonly yes'

docker ps --filter name=poj-redis
docker exec poj-redis redis-cli PING
```

应当得到 `PONG`。如果容器刚启动还没准备好，稍等后再执行最后一条。容器退出时用 `docker logs --tail 30 poj-redis` 查看启动错误。以后启动已有容器用 `docker start poj-redis`。修改 env 文件后，已有容器仍保留创建时的值。

- 左边的 6379 是 Windows 端口，右边的是容器端口。只绑定本机回环地址。如果本机端口被占用，把左边改为 6380，后面的 Core 配置同步修改。容器内 redis-cli 仍使用 6379。
- 单引号让 PowerShell 原样传递脚本。容器内 sh 从环境中展开密码，缺失时直接退出。这里沿用镜像启动脚本初始化 Redis，密码使用上面生成的纯十六进制串。
- Redis 主要在内存中操作数据。AOF 将写操作追加记录到磁盘，命名卷保存 /data 下的文件。重启后未过期的 Key 可能还在，所以实验时要主动控制目标 Key 的状态。POJ 的题面可以从 MySQL 重建，开 AOF 是为了观察持久化，缓存本身允许丢失。

参考 [Redis Docker 部署](https://redis.io/docs/latest/operate/oss_and_stack/install/install-stack/docker/)、[redis-cli 认证与交互](https://redis.io/docs/latest/develop/tools/cli/)。

## 三、先做一遍 Redis 客户端

在 PowerShell 执行下面这一行进入交互界面。

```powershell
docker exec -it poj-redis redis-cli
```

看到 `127.0.0.1:6379>` 后，以下命令逐行输入，先猜结果再按回车。练习用 `poj:lab:` 前缀，和业务数据分开。

### 3.1 String 和过期时间

```redis
SET poj:lab:title "A + B" EX 30
GET poj:lab:title
TYPE poj:lab:title
TTL poj:lab:title
GET poj:lab:title
TTL poj:lab:title
```

SET 写入字符串，EX 的单位是秒。GET 只取值，不会把计时器重新拨回 30。等 30 秒再执行 GET 和 TTL，分别应该看到 `(nil)` 与 `-2`。TTL 为 `-1` 表示 Key 存在但没有到期时间。Redis 可以在访问时识别过期键，也会主动检查部分带过期时间的键，不需要 Java 写定时任务逐个删除。

再试一次，观察一个容易踩的坑。

```redis
SET poj:lab:title old EX 60
SET poj:lab:title new
TTL poj:lab:title
DEL poj:lab:title
DEL poj:lab:title
```

普通 SET 覆盖旧值时会移除旧 TTL，这里得到 -1。两次 DEL 分别返回 1 和 0，说明重复删除是安全的。项目中每次写入都带有效期。分两次发送 SET 和 EXPIRE 时，应用可能在两条命令之间退出，留下永久 Key。

### 3.2 其余四种常见结构

```redis
HSET poj:lab:problem title "A+B" timeLimitMs 1000
HGET poj:lab:problem title
HGETALL poj:lab:problem

RPUSH poj:lab:queue 101 102 103
LPOP poj:lab:queue
LRANGE poj:lab:queue 0 -1

SADD poj:lab:solved 1001 1001 1002
SCARD poj:lab:solved
SISMEMBER poj:lab:solved 1001

ZADD poj:lab:rank 8 user1 13 user2 6 user3
ZRANGE poj:lab:rank 0 1 REV WITHSCORES
ZREVRANK poj:lab:rank user1

DEL poj:lab:problem poj:lab:queue poj:lab:solved poj:lab:rank
QUIT
```

| 类型 | 观察结果 | POJ 中可以怎样理解 |
| --- | --- | --- |
| Hash | 可以单独取得 title | 适合按字段读写，嵌套样例仍需要编码 |
| List | 左端弹出 101，剩 102、103 | 有顺序，可重复。LPOP 后进程退出也不会自动重新投递，保留已有 RabbitMQ 判题链路 |
| Set | 只有 2 个不同题号，1001 存在 | 用户做过哪些题 |
| ZSet | 前两名是 user2 和 user1，user1 的逆序下标为 1 | 可以按分数排名，显示名次时下标加一 |

本章详情每次都整体返回，选 String 存 JSON 最直观。Redis 只保存一串字节，Java 负责理解其中的字段。用 GET 读取 Hash 会报 WRONGTYPE，因为命令和数据类型不匹配。可查 [Redis 数据类型](https://redis.io/docs/latest/develop/data-types/)、[SET](https://redis.io/docs/latest/commands/set/) 和 [TTL](https://redis.io/docs/latest/commands/ttl/)。

## 四、把 Core 接到 Redis

### 4.1 依赖和配置

在 `poj-core/pom.xml` 的普通 `<dependencies>` 中，紧跟 RabbitMQ starter 加入下面这项。版本交给现有 Spring Boot 4.2.0 父 POM 管理。重新加载 IDEA Maven 项目。

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-data-redis</artifactId>
</dependency>
```

打开 `poj-core/src/main/resources/application.yml`。以下展示需要合并的部分，**保留其他配置，不要再建第二个 spring 节点**。原 config.import 列表只追加最后一项。这里要求本地密码文件存在，配置错误时尽早发现，运行时 Redis 服务停止则按第六节降级。

```yaml
spring:
  config:
    import:
      - "optional:file:./.env[.properties]"
      - "optional:file:../judge-local.properties"
      - "optional:file:../rabbit-local.properties"
      - "file:../redis-local.properties"
  data:
    redis:
      host: 127.0.0.1
      port: 6379
      password: ${REDISCLI_AUTH}
      database: 0
      connect-timeout: 500ms
      timeout: 500ms

logging:
  level:
    com.persimmon.pojbackend.service.ProblemDetailCache: DEBUG
    com.persimmon.pojbackend.mapper.ProblemMapper: DEBUG
    com.persimmon.pojbackend.mapper.ProblemTestCaseMapper: DEBUG
```

工作目录应是 `POJbackend/poj-core`，与之前两个共享文件的相对路径一致。数据库 0 和 redis-cli 默认选择一致。连接超时限制建立连接的等待，读取超时限制等结果的时间。两个 500ms 是本机实验值，不能直接推导出请求的总耗时上限。尤其要考虑网关已有的 3 秒超时。Mapper DEBUG 会打印 SQL 参数，**只在本地使用测试题，实验后删除整个新增的 logging 配置**，避免记录隐藏用例。

### 4.2 谁真正发出了 GET？

```text
ProblemService                  决定何时查缓存、何时查 MySQL
  └─ ProblemDetailCache         生成 Key，把 ProblemVO 与 JSON 互转
      └─ StringRedisTemplate    把 Key 和 JSON 字符串编码成字节
          └─ Lettuce            通过 TCP 发送 Redis 协议命令
              └─ Redis          在内存中找 Key 并返回字节或空值
```

引入 starter 后，Spring Boot 根据配置创建连接工厂和模板，默认客户端是 Lettuce。它使用 Netty 处理网络 I/O，普通命令可以复用连接。我们调用的同步模板会等待结果，MVC 请求线程仍会等待 Redis 响应。无需自己给每个请求新建连接，也无需让 Redis 注册到 Eureka。

例如执行 `GET abc` 时，客户端可以用 RESP 把它编码为 `*2\r\n$3\r\nGET\r\n$3\r\nabc\r\n`。星号后面是数组元素数，两个美元符号后面分别是命令和 Key 的字节长度。即使值包含换行，也可以按字节长度读取。协议和 JSON 各管一层，前者负责传输命令及结果，后者让 Core 可以还原 Java 对象。

参考 [Spring Boot 对 Redis 的自动配置](https://docs.spring.io/spring-boot/reference/data/nosql.html)、[配置项](https://docs.spring.io/spring-boot/appendix/application-properties/index.html) 和 [RESP 协议](https://redis.io/docs/latest/develop/reference/protocol-spec/)。

## 五、实现详情缓存

以下 Java 路径都相对于 `poj-core/src/main/java/com/persimmon/pojbackend/`。先看调用方式，理解为什么要传入一个函数。

```java
return detailCache.getOrLoad(id, () -> loadPublicDetail(id));
```

`() -> loadPublicDetail(id)` 是一段稍后可以执行的代码，类型是 `Supplier<ProblemVO>`。只有调用它的 `get()` 才会查询数据库。假如直接传 `loadPublicDetail(id)` 的结果，Java 在进入缓存方法前就已经执行了两条 SQL，命中也省不下来。

### 5.1 新建 service/ProblemDetailCache.java

```java
package com.persimmon.pojbackend.service;

import com.persimmon.pojbackend.vo.ProblemVO;
import java.time.Duration;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Component
public class ProblemDetailCache {
    private static final Logger log = LoggerFactory.getLogger(ProblemDetailCache.class);
    private static final Duration TTL = Duration.ofMinutes(30);

    private final StringRedisTemplate redis;
    private final JsonMapper json;

    public ProblemDetailCache(StringRedisTemplate redis, JsonMapper json) {
        this.redis = redis;
        this.json = json;
    }

    private static String key(long id) {
        return "poj:problem:detail:v1:" + id;
    }

    public ProblemVO getOrLoad(long id, Supplier<ProblemVO> loader) {
        String k = key(id);
        String raw;
        try {
            raw = redis.opsForValue().get(k);
        } catch (DataAccessException ex) {
            // 本次请求直接回源，避免再尝试一次 SET。
            warn("GET", id, ex);
            return loader.get();
        }

        if (raw != null) {
            try {
                ProblemVO hit = json.readValue(raw, ProblemVO.class);
                // 防止把格式合法但题号错误的内容当成命中。
                if (hit != null && Long.toString(id).equals(hit.id())
                        && hit.title() != null && hit.statement() != null
                        && hit.examples() != null) {
                    log.debug("HIT problemId={}", id);
                    return hit;
                }
                log.warn("Invalid cached detail problemId={}", id);
            } catch (JacksonException ex) {
                warn("DECODE", id, ex);
            }
            // 旧格式或损坏的值不返回给用户。回源成功后覆盖它。
        }

        log.debug("MISS problemId={}", id);
        // 放在缓存异常处理范围外。保留原来的 404 和数据库异常。
        ProblemVO result = loader.get();
        try {
            String value = json.writeValueAsString(result);
            redis.opsForValue().set(k, value, TTL);
            log.debug("SET problemId={}", id);
        } catch (DataAccessException | JacksonException ex) {
            // 已经成功查到正确题面，缓存写失败也可以返回。
            warn("SET", id, ex);
        }
        return result;
    }

    public void evict(long id) {
        try {
            Boolean removed = redis.delete(key(id));
            log.debug("DEL problemId={} removed={}", id, removed);
        } catch (DataAccessException ex) {
            warn("DEL", id, ex);
        }
    }

    private static void warn(String operation, long id, RuntimeException ex) {
        // 不记录密码、题面、样例或整个 JSON。
        log.warn("Problem cache {} failed problemId={} error={}",
                operation, id, ex.getClass().getSimpleName());
    }
}
```

这里使用 Boot 4 默认的 [Jackson 3 JsonMapper](https://docs.spring.io/spring-boot/reference/features/json.html)，留意导包是 `tools.jackson`。Jackson 3 的 JacksonException 属于运行时异常。已有 Web MVC 依赖提供 JSON 支持。Spring Data 会把常见 Redis 连接和命令失败转换成 Spring 的 DataAccessException。MyBatis 也可能抛同一个体系的异常，所以捕获范围只包缓存操作，防止把 MySQL 故障误判为 Redis 故障并重复查询。

| Java 操作 | 用 redis-cli 理解它 |
| --- | --- |
| opsForValue().get(k) | GET key，未命中得到 null |
| json.readValue(raw, ProblemVO.class) | 本地解析 JSON，恢复 record 和 List<Example> |
| opsForValue().set(k, value, TTL) | 相当于 SET key value EX 1800，客户端也可能使用毫秒单位 |
| redis.delete(k) | DEL key，返回 false 通常表示原本就不存在 |

不要把格式检查当成权限控制。能向 Redis 写入任意 JSON 的进程也能伪造相同题号，因此本机 Redis 只供可信应用使用。格式版本变更时更新 Key 前缀。

### 5.2 修改 service/ProblemService.java

给现有两个字段旁边加一个字段，**替换原来的两参数构造器**。原有 problems、testCases 声明保留。

```java
private final ProblemDetailCache detailCache;

public ProblemService(ProblemMapper problems, ProblemTestCaseMapper testCases,
                      ProblemDetailCache detailCache) {
    this.problems = problems;
    this.testCases = testCases;
    this.detailCache = detailCache;
}
```

把原来的 `getPublicDetail` 换成下面两个方法。保持原有静态导入 `ProblemVO.toProblemVO`。Controller、VO 和 Mapper 均不需要修改。

```java
public ProblemVO getPublicDetail(long id) {
    return detailCache.getOrLoad(id, () -> loadPublicDetail(id));
}

private ProblemVO loadPublicDetail(long id) {
    Problem problem = requireProblem(problems.selectOne(Wrappers.<Problem>lambdaQuery()
            .eq(Problem::getId, id)
            .eq(Problem::getStatus, PUBLISHED)));

    List<ProblemTestCase> samples = testCases.selectList(Wrappers.<ProblemTestCase>lambdaQuery()
            .eq(ProblemTestCase::getProblemId, id)
            .eq(ProblemTestCase::getIsSample, true)
            .orderByAsc(ProblemTestCase::getCaseNo));
    return toProblemVO(problem, samples);
}
```

注意这两层过滤。第一层只选 PUBLISHED，草稿和不存在的题号触发原有 404，根本走不到 SET。第二层只选 isSample=true，否则即便返回类型叫 ProblemVO，也有可能把隐藏用例装进 examples。当前不缓存 404，重复访问不存在的题号仍会查库，下一阶段再研究缓存穿透。

## 六、管理员写入后，什么时候删除缓存？

读路径按需填充，写路径修改数据库后删除对应副本，下次读取重新填充，这种方式叫 **Cache Aside（旁路缓存）**。应用决定何时访问两边，Redis 不会自动监听 MySQL。

假设将来允许修改公开题面，如果在事务还未提交时就执行 DEL，会出现这样的时序。

```text
管理员事务 A         UPDATE 题目，尚未提交 → DEL                → COMMIT
读请求 B                                      GET 未命中
                                              SELECT 读到旧值
                                              SET 旧值
```

事务方法末尾执行完最后一行 Java 时，Spring 事务代理通常还没提交。这里用事务回调把 DEL 放到提交成功之后。回滚时回调不会执行。它和上次 Outbox 的区别是，回调保存在本进程内，进程退出后没有持久化的待办记录。

### 6.1 给 ProblemService 增加两个 import 和一个私有方法

```java
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
```

```java
// 仅在下面两个由 Spring 开启事务的写方法中调用。
private void evictAfterCommit(long id) {
    TransactionSynchronizationManager.registerSynchronization(
            new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    detailCache.evict(id);
                }
            });
}
```

### 6.2 编辑草稿

保留 `updateDraft` 的 `@Transactional`、校验、行锁和所有原有写操作。只在这个方法末尾已有的 insertTestCases 后加一行。注意不要改到 create 的相似位置。

```java
    insertTestCases(id, request.testCases());
    evictAfterCommit(id);  // 新增
}
```

### 6.3 发布题目

原来的 publish 没有事务注解，**将整个方法替换**。继续保留原来的幂等行为。

```java
@Transactional
public void publish(long id) {
    int changed = problems.update(null, Wrappers.<Problem>lambdaUpdate()
            .eq(Problem::getId, id)
            .eq(Problem::getStatus, DRAFT)
            .set(Problem::getStatus, PUBLISHED));

    if (changed == 0) {
        requireProblem(problems.selectById(id));
        return; // 已发布的题重复发布，没有状态变化。
    }
    evictAfterCommit(id);
}
```

两个方法都由 Controller 调用 Spring 管理的 Service，事务代理能生效。别在没有事务的普通方法里直接注册这个回调，否则可能看到 `Transaction synchronization is not active`。参阅 [Spring 事务同步回调](https://docs.spring.io/spring-framework/docs/current/javadoc-api/org/springframework/transaction/support/TransactionSynchronization.html)。

**这里有个值得主动验证的细节。** 正常情况下草稿从来没有被缓存，编辑和首次发布时 DEL 多半都返回 false。这很合理。新建时自增 ID 没有历史公开结果，所以连 DEL 都省掉。保留两个回调是为了练习写入边界，后面的实验用一个无效占位值让你看到删除真的发生了。

提交后删除仍有局限。例如读请求先读到旧数据，写请求随后提交并删除，先前的读请求最后才 SET 旧值。还有可能提交后进程崩溃，或 Redis 离线导致 DEL 失败。30 分钟 TTL 只能让写入的副本最终过期。以后增加下架、删除功能时，即使增加相同回调，也不能依靠 TTL 保证立即撤销可见性。可以考虑先查权威状态和版本，再按版本缓存正文，或者用可靠事件重试失效。现有项目没有这两个接口，本章不新增它们。

## 七、用一条测试题验证完整链路

### 7.1 启动并登录

保持 MySQL、RabbitMQ、Redis、Eureka 运行。先只开一个 Core，方便找日志。实验直接请求 8080，排除 Gateway 熔断和多实例分流的干扰。Judge 不参与题目查询。用后端根目录的一个 PowerShell 窗口执行。

```powershell
mvn -pl poj-core -DskipTests compile
mvn -pl poj-core spring-boot:run
```

编译成功再启动。另开一个 PowerShell 窗口，以下步骤连续在同一个窗口完成。使用本地测试库和管理员账号，脚本会真实创建并发布一道题，目前没有删除接口。若只想读已有题，可用普通账号登录，跳过 7.2，将已有发布题号赋给 `$problemId`，并按下面的定义设置 `$key` 和 `$url`。

```powershell
$base = 'http://127.0.0.1:8080'
$cred = Get-Credential -Message '输入本地 POJ 账号和密码'
try {
    $body = @{ username = $cred.UserName; password = $cred.GetNetworkCredential().Password } | ConvertTo-Json -Compress
    $login = Invoke-RestMethod -Method Post -Uri "$base/api/auth/login" -ContentType 'application/json; charset=utf-8' -Body ([Text.Encoding]::UTF8.GetBytes($body)) -ErrorAction Stop
    if (-not $login.accessToken) { throw '登录响应缺少 accessToken' }
    $headers = @{ Authorization = "Bearer $($login.accessToken)" }
} finally {
    Remove-Variable cred, body, login -ErrorAction SilentlyContinue
}
```

### 7.2 验证草稿不可见、编辑和发布后删除

```powershell
$draft = @{
    title = 'Redis Lab A+B'
    statement = 'Print the sum of a and b.'
    inputDescription = 'Two integers.'
    outputDescription = 'One integer.'
    timeLimitMs = 1000
    memoryLimitMb = 128
    testCases = @(
        @{ sample = $true; input = '1 2'; expectedOutput = '3' }
        @{ sample = $false; input = '12341 54321'; expectedOutput = '66662' }
    )
}
$adminUrl = "$base/api/admin/problems"
$ct = 'application/json; charset=utf-8'
$data = [Text.Encoding]::UTF8.GetBytes(($draft | ConvertTo-Json -Depth 6))
$created = Invoke-RestMethod -Method Post -Uri $adminUrl -Headers $headers -ContentType $ct -Body $data -ErrorAction Stop
$problemId = $created.id
if (-not $problemId) { throw '创建题目失败' }
$key = "poj:problem:detail:v1:$problemId"
$url = "$base/api/problems/$problemId"

try {
    Invoke-RestMethod -Uri $url -Headers $headers -ErrorAction Stop
    throw '草稿不应该能查到'
} catch {
    if (-not $_.Exception.Response -or [int]$_.Exception.Response.StatusCode -ne 404) { throw }
    Write-Output '草稿返回 404，符合预期'
}
docker exec poj-redis redis-cli EXISTS $key
```

期望 EXISTS 为 0。接下来只为刚创建的测试题手动写一个短期占位符，模拟 Key 已存在。它不是合法的详情 JSON，不要用真实隐藏数据做占位符。

```powershell
docker exec poj-redis redis-cli SET $key marker EX 120
$draft.title = 'Redis Lab A+B v2'
$data = [Text.Encoding]::UTF8.GetBytes(($draft | ConvertTo-Json -Depth 6))
Invoke-RestMethod -Method Put -Uri "$adminUrl/$problemId" -Headers $headers -ContentType $ct -Body $data -ErrorAction Stop
docker exec poj-redis redis-cli EXISTS $key

docker exec poj-redis redis-cli SET $key marker EX 120
Invoke-RestMethod -Method Post -Uri "$adminUrl/$problemId/publish" -Headers $headers -ErrorAction Stop
docker exec poj-redis redis-cli EXISTS $key
```

两次 SET 都应返回 OK，两次 EXISTS 都应返回 0。确认 Core 有两次 `DEL ... removed=true`。两个写接口成功时返回 204，PowerShell 没有显示正文是正常的。此时发布成功，Redis 里仍没有题目，等第一次读取再填充。

### 7.3 三次请求到底查了几次数据库？

先关闭正在自动请求此题的前端页面。以下 DEL 只清当前测试 Key，方便重复实验。

```powershell
docker exec poj-redis redis-cli DEL $key
1..3 | ForEach-Object {
    $detail = Invoke-RestMethod -Uri $url -Headers $headers -ErrorAction Stop
    [pscustomobject]@{
        Request = $_
        Id = $detail.id
        Title = $detail.title
        Examples = $detail.examples.Count
    }
}
docker exec poj-redis redis-cli TTL $key
docker exec poj-redis redis-cli --raw GET $key
```

| 顺序 | Core 详情缓存日志 | 两个 Mapper 的 Preparing 日志 |
| --- | --- | --- |
| 第一次 | MISS → SET | problem 一条、problem_test_case 一条 |
| 第二次 | HIT | 0 条 |
| 第三次 | HIT | 0 条 |

只统计这三次请求期间的题目查询，别把 Outbox 定时任务、刚才发布的 UPDATE 算进来。三次都应返回 v2 标题和一个样例。TTL 应接近 1800，稍等再读会变小。GET 的 JSON 应有 `1 2` 和 `3`，不能有 `12341 54321`、`66662` 或 `testCases`。即便用管理员账号，请求普通详情路径也只能得到普通 VO。

想验证管理员查询不会把隐藏数据写入共享缓存，可以用管理员登录态再执行下面这组命令。

```powershell
docker exec poj-redis redis-cli DEL $key
$adminDetail = Invoke-RestMethod -Uri "$adminUrl/$problemId" -Headers $headers -ErrorAction Stop
$adminDetail.testCases.Count
docker exec poj-redis redis-cli EXISTS $key
```

本章新建的题应返回 2 和 0。也可以换普通账号登录重试 7.3，或启动 Gateway 后把 `$url` 改为 `"http://127.0.0.1:8088/api/problems/$problemId"` 再读一次。只要 Core 指向同一个 Redis 数据库，结果就能共享。

### 7.4 不等半小时，主动让它过期

```powershell
$null = Invoke-RestMethod -Uri $url -Headers $headers -ErrorAction Stop
docker exec poj-redis redis-cli EXPIRE $key 3
Start-Sleep -Seconds 4
docker exec poj-redis redis-cli TTL $key
$null = Invoke-RestMethod -Uri $url -Headers $headers -ErrorAction Stop
docker exec poj-redis redis-cli TTL $key
```

预计 EXPIRE 返回 1，两个 TTL 依次为 -2、接近 1800。这次模拟了自然过期。还可以把值改成 `marker` 再访问一次，观察 DECODE 告警、MISS、SET 以及修复后的 JSON。

### 7.5 Redis 宕机，题目还能打开吗？

只停止本章的本地 Redis，保持 Core 和 MySQL 运行。用 finally 确保请求出错也会尝试恢复容器。

```powershell
try {
    docker stop poj-redis
    if ($LASTEXITCODE -ne 0) { throw 'Redis 容器停止失败' }
    $fallback = Invoke-RestMethod -Uri $url -Headers $headers -TimeoutSec 10 -ErrorAction Stop
    $fallback.title
} finally {
    docker start poj-redis
}
```

等待几秒，再执行下面的恢复检查。PING 返回 PONG 后继续。

```powershell
docker exec poj-redis redis-cli PING
docker exec poj-redis redis-cli DEL $key
1..2 | ForEach-Object {
    (Invoke-RestMethod -Uri $url -Headers $headers -ErrorAction Stop).title
}
Remove-Variable headers -ErrorAction SilentlyContinue
```

停机期间应能看到 GET failed 和两条查询，用户拿到正确标题。恢复后如果 Lettuce 还在重连，稍等再试，最终应再次观察到 SET 和 HIT。这里主动 DEL 是为了排除 AOF 恢复旧 Key 的影响。

想一想，密码填错也可能一直回源，HTTP 仍然返回 200。**页面正常只能证明题目能打开，HIT 日志和 SQL 次数才能证明缓存起作用。** 如果 Redis 长时间不可用，所有请求都会给 MySQL 增加压力。本章只有单次请求的回退逻辑，尚未实现缓存故障熔断和回源并发限制。

## 八、出现问题时先查哪里

| 现象 | 排查方向 |
| --- | --- |
| 启动报告找不到 redis-local.properties | 检查文件名有没有多出 .txt，IDEA 工作目录是否为 poj-core |
| 容器内 PONG，Core 持续 GET failed | 容器内 PING 没有经过 Windows 端口映射。用 `docker port poj-redis` 看映射，核对配置、密码文件与当前容器创建时间 |
| 401 或 403 | 重新登录检查 JWT。管理员写接口还要求 ADMIN 角色 |
| 不断 MISS，TTL 一直为 -2 | 检查响应是否为 404、日志有无 SET failed、题号及数据库编号是否一致 |
| 每次都 DECODE | 检查 GET 的原始 JSON、Jackson 导包和 VO 版本。只删除这一个测试 Key |
| 编辑时 409 | 已发布的题无法编辑，回到 7.2 使用新草稿 |
| 明明有两个 Core，却只有一个打印 HIT | 直接请求固定端口只会访问指定实例。对同一个题号先访问 8080 再访问 8081，确认两个实例均已更新且 Redis 配置一致 |

实验结束后关闭临时 DEBUG 日志。不要用 FLUSHALL 清理缓存，测试 Key 可以等它自行到期。若你重建本地 MySQL 并从头分配题号，要同时更换缓存命名空间或清理对应旧题缓存，避免新题号读到旧数据。

## 九、这一阶段学到了什么

试着合上代码，沿着一次请求回答三个问题。

1. **为什么第二次请求可以省掉两条 SQL？** 缓存的是已经组装好的公开 VO，命中时直接返回，传入的 loader 根本没有执行。
2. **为什么发布成功时 Redis 里可以没有数据？** MySQL 保存权威记录，Redis 里的详情按访问需求生成。发布后没人看的题目不占缓存空间。
3. **为什么 100 个请求同时首次访问，仍可能执行很多条 SQL？** 每个线程都可能在第一个 SET 前完成 GET，大家都观察到未命中。Redis 单条命令的原子性不能覆盖 Java 中跨越 GET、两次 SQL 和 SET 的整段流程。

下一阶段就从第三个问题继续。再分别试想大量请求随机访问不存在的题号，以及许多热门题在同一时刻过期，看看这三种场景给数据库带来的压力有什么不同。
