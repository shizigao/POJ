# 第 20 篇 · SSE 实时判题结果推送与 Redis Pub/Sub 多实例广播

先做一个预测。浏览器正在等第 107 号提交，长连接开在 Core A。Judge 把 AC 回报给 Core B。B 能不能直接拿到 A 内存中的连接对象，往里面写一条消息？

两个 JVM 的内存彼此独立。我们需要解决两段通信。**Redis Pub/Sub 负责让 B 通知 A，SSE 负责让 A 把新状态推给浏览器。** 最后会用两个端口把这两段通信分别验证出来。

本章改动集中在 Core、Gateway 和前端提交详情页，直接复用原有依赖。没有新数据库表，沿用现有 Judge HTTP 接口、RabbitMQ 和 JWT。建议先做到第六节，再写前端，最后做双实例实验。下面的命令默认从 `E:\Projects\POJ\POJbackend` 开始，支持 Windows PowerShell 5.1 和 7。

## 一、从现有轮询出发

打开 `POJfrontend/src/views/SubmissionDetailView.vue`。现在的 refresh 会请求 GET /api/submissions/{id}，如果仍是 PENDING 或 RUNNING，就在上次请求结束 1500ms 后再查。每次返回的 SubmissionDetail 里还有 sourceCode。同一份源码在等待时反复传输，判题结束后也要等下一轮查询才看到结果。

这次保留第一次 GET 获取源码和基本信息。只有仍在判题时才建立 SSE 流。后续推送只发状态，收到终态后结束。历史 AC、WA 等记录直接显示，根本不建长连接。

```mermaid
sequenceDiagram
    participant V as Vue 提交详情
    participant G as Gateway
    participant A as Core A
    participant R as Redis
    participant B as Core B
    participant M as MySQL
    participant J as Judge
    V->>G: GET /api/submissions/107
    G->>B: 普通详情请求
    B-->>V: PENDING 及源码（经 Gateway）
    V->>G: GET /api/submissions/107/events
    G->>A: 保持事件流
    A->>M: 验证归属，登记后再读
    A-->>V: status PENDING（经 Gateway）
    J->>B: 领取任务
    B->>M: 提交 RUNNING
    B->>R: PUBLISH 107
    R-->>A: 107
    A->>M: 查询最新状态
    A-->>V: status RUNNING
    J->>B: 回报 AC
    B->>M: 提交 AC
    B->>R: PUBLISH 107
    R-->>A: 107
    A->>M: 查询最新状态
    A-->>V: status AC，结束响应
```

图里省略了部分返回路径。Gateway 在一次 HTTP 请求开始时选定实例，同一条 SSE 流的后续字节都沿原连接返回。只有重新建立连接才有机会选到另一个实例。正常运行不用粘性会话，也不要求领取、回报和浏览器连接落到同一个 Core。

### 1.1 SSE 到底是什么？

普通 JSON 接口通常一次返回完整正文。SSE 也是 HTTP，请求成功后响应类型为 text/event-stream，服务端保持正文开放，持续写入 UTF-8 文本。下面是一次响应的示意内容，注意每组之后的空行。

```text
event:status
data:PENDING

:ping

event:status
data:RUNNING

event:status
data:AC

```

- event 是事件名，本章只定义 status。data 是数据，这里只发一个枚举名。每个请求的 URL 已经绑定一个提交，因此不用传源码、用户资料、隐藏样例或领取令牌。
- 空行表示一帧结束。一次网络读取可能读到半帧，也可能读到三帧。第七节会手动处理这个问题。
- 冒号开头是注释，客户端忽略。约每 10 秒送一次心跳，帮助保活、检测断连。心跳没有判题含义，也不会给 JWT 续期。
- SSE 适合服务端单向通知。提交代码继续用 POST，查询详情继续用 GET。需要双方持续发消息的聊天场景再考虑 WebSocket。

浏览器原生 EventSource 自带重连，但构造选项没有通用自定义请求头入口。第 18、19 篇使用 Authorization: Bearer，直接 new EventSource(url) 无法按现有方式携带它。这里使用 Fetch 读取 SSE 格式的响应，自己实现断线处理。不要为方便把 JWT 拼到 URL 上。参考 [MDN 的 SSE 格式](https://developer.mozilla.org/en-US/docs/Web/API/Server-sent_events/Using_server-sent_events) 和 [EventSource 构造选项](https://developer.mozilla.org/en-US/docs/Web/API/EventSource/EventSource)。

### 1.2 已经有 RabbitMQ，为什么还需要 Redis Pub/Sub？

| 对比项 | 现有 RabbitMQ 判题任务 | 本章 Redis Pub/Sub 通知 |
| --- | --- | --- |
| 目标 | 一份提交交给一个成功领取它的 Worker | 每个在线 Core 都要有机会检查自己的连接 |
| 当前拓扑 | 多个消费者竞争同一队列 | 所有 Core 订阅同一频道 |
| 消息内容 | 待领取的提交 ID | 状态可能已变化的提交 ID |
| 掉线后 | 依靠队列、ACK、重试和数据库补领处理 | 离线期间的通知不会补发 |
| 最终依据 | 数据库任务状态和 claimToken | 数据库最新状态 |

RabbitMQ 也能通过 fanout 交换机和每实例独立队列实现广播。本章复用 Redis 学习更轻量的通知方式。Redis Pub/Sub 是至多一次交付，频道不存历史。PUBLISH 的返回值只能说明交给了多少订阅客户端，不能证明浏览器收到了结果。Redis 的频道也不按数据库编号隔离，所以频道名加了环境前缀 dev。详见 [Redis Pub/Sub 交付语义](https://redis.io/docs/latest/develop/pubsub/)。

### 1.3 哪些事情不能依赖推送？

数据库仍然是判题结果的依据。Redis 广播的 107 可以理解成“请检查 107”。即使一条旧通知晚到了，Core 也会去读现在的状态。这样允许从 PENDING 直接看到 AC，不保证每个中间状态都被用户看到。若需求改成审计所有状态变化，需要持久化事件记录和重放机制。本章没有实现事件日志，也不需要用 Last-Event-ID 假装可以重放。

## 二、在什么时候发布通知？

后端 Java 文件均相对于 `POJbackend/poj-core/src/main/java/com/persimmon/pojbackend/`。先列出本次要动的地方。

| 文件 | 改动 |
| --- | --- |
| service/SubmissionChanged.java、service/SubmissionPublisher.java | 新建，事务成功后广播 ID |
| service/InternalJudgeTaskService.java | 领取成功、首次回报成功时登记事件 |
| service/SubmissionService.java | 增加只查自己提交状态的方法 |
| service/SubmissionStreams.java | 新建，管理当前实例的连接、心跳和状态补查 |
| config/SubmissionPushConfig.java | 新建，每个 Core 启动一个 Redis 监听容器 |
| controller/SubmissionController.java | 新增 GET /api/submissions/{id}/events |
| poj-gateway/src/main/resources/application.yml | 在普通 API 路由前加入独立 SSE 路由 |

### 2.1 新建 service/SubmissionChanged.java

```java
package com.persimmon.pojbackend.service;

public record SubmissionChanged(long id) {}
```

这是 JVM 内的 Spring 事件。它由业务代码发布，由同一进程内的监听器接收。到下一步调用 Redis 后才会跨进程。

### 2.2 新建 service/SubmissionPublisher.java

```java
package com.persimmon.pojbackend.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
public class SubmissionPublisher {
    public static final String CHANNEL = "poj:dev:submission:changed:v1";
    private static final Logger log = LoggerFactory.getLogger(SubmissionPublisher.class);
    private final StringRedisTemplate redis;

    public SubmissionPublisher(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void publish(SubmissionChanged event) {
        try {
            Long receivers = redis.convertAndSend(CHANNEL, Long.toString(event.id()));
            log.info("SSE_PUBLISH id={} receivers={}", event.id(), receivers);
        } catch (RuntimeException ex) {
            // 判题结果已经提交。通知失败只影响实时性，等待补查。
            log.warn("SSE_PUBLISH_FAILED id={} error={}", event.id(), ex.getClass().getSimpleName());
        }
    }
}
```

为什么不能在 UPDATE 后立即 PUBLISH？假设 B 已经 UPDATE，但还没 COMMIT。A 收到消息后读取 MySQL，仍可能看见 RUNNING。B 随后提交 AC，却没有新的通知。更糟的是，若 B 回滚，之前发出的通知也无法自动撤回。

@TransactionalEventListener 的 AFTER_COMMIT 让监听器在事务成功提交后执行。当前方法没有开启异步执行，提交后发送 Redis 消息仍会占用一点回报请求时间。Redis 发布失败只记日志，不能把已成功写回的判题结果再判为失败。若数据库刚提交进程就退出，本地事件仍可能丢失，后文有补查。参见 [Spring 事务事件](https://docs.spring.io/spring-framework/reference/data-access/transaction/event.html)。

### 2.3 修改 service/InternalJudgeTaskService.java

新增 import。

```java
import org.springframework.context.ApplicationEventPublisher;
```

保留 submissions、problems、testCases 三个字段。将原有构造器替换成下面这段，包含一个新增字段。

```java
    private final ApplicationEventPublisher events;

    public InternalJudgeTaskService(
            SubmissionMapper submissions,
            ProblemMapper problems,
            ProblemTestCaseMapper testCases,
            ApplicationEventPublisher events) {
        this.submissions = submissions;
        this.problems = problems;
        this.testCases = testCases;
        this.events = events;
    }
```

在 claim 方法中，找到生成 claimToken 后的条件更新。原来的 if 连同右大括号一起替换，保留下方的 selectById、读取用例和返回 JudgeTaskVO 逻辑。

```java
        if (submissions.claimForWorker(id, claimToken.toString()) != 1) {
            return null;
        }
        events.publishEvent(new SubmissionChanged(id));
```

如果领取失败，提前返回，没有事件。若后面发现题目缺失或没有测试用例，现有代码在**同一事务**内还会写 SYSTEM_ERROR。监听器到事务提交后才广播，A 再查时看到的是最后的 SYSTEM_ERROR，不必为这条分支额外发一次。

在 report 中只替换第一次判断 finishWorkerClaim 更新成功的 if 块。

```java
        if (submissions.finishWorkerClaim(id, claimToken, status) == 1) {
            events.publishEvent(new SubmissionChanged(id));
            return;
        }
```

保留两个方法原来的 @Transactional，以及 report 后半段的重复回报校验。相同结果重复回报会沿原有逻辑直接返回，不能在那个分支再发布。事务回滚时不会触发 AFTER_COMMIT。没有事务的方法直接发布这个事件默认也不会执行该监听器。

**还有两条路径要想清楚。** PENDING 在创建提交时写入，页面打开时主动读取，不需要为创建提交再发一次广播。recoverExpired() 当前返回批量更新条数，拿不到每个被清理的 ID。本章让它走后面的低频状态补查，可能晚约 30 秒显示超时收尾结果。正常 claim 和 report 都有即时通知。这样不动原有恢复 SQL。

## 三、让 Core 持有并管理浏览器连接

### 3.1 修改 service/SubmissionService.java

在现有 getMine 方法前加入下面的方法。原有 getMine 继续负责首次返回源码。

```java
    // 只取状态。提交 ID 和当前用户 ID 必须同时匹配。
    public String statusOfMine(long userId, long submissionId) {
        Submission row = submissions.selectOne(Wrappers.<Submission>lambdaQuery()
                .select(Submission::getStatus)
                .eq(Submission::getId, submissionId)
                .eq(Submission::getUserId, userId));
        if (row == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "提交记录不存在");
        }
        return row.getStatus();
    }
```

这里有两层校验。JWT 说明请求者是谁，SQL 的 user_id 条件说明这份提交是否属于他。登录成功的用户仍然不能订阅别人的提交。对不存在和无权查看统一返回 404。此处每次 SELECT 只取 status，避免反复读取 MEDIUMTEXT 源码。

### 3.2 新建 service/SubmissionStreams.java

先看 open，再看 changed，最后看内部类 Stream 的 update。一个 Stream 对应一个页面的一个连接。两个标签页看同一题的同一份提交时，也需要两条连接。

```java
package com.persimmon.pojbackend.service;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Service
public class SubmissionStreams {
    private static final Logger log = LoggerFactory.getLogger(SubmissionStreams.class);
    private final SubmissionService submissions;
    private final JwtSessionService sessions;
    // 一个浏览器标签页一条连接。同一份提交可以同时有多条连接。
    private final Set<Stream> streams = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService timer =
            Executors.newSingleThreadScheduledExecutor();

    public SubmissionStreams(SubmissionService submissions, JwtSessionService sessions) {
        this.submissions = submissions;
        this.sessions = sessions;
    }

    @PostConstruct
    void start() {
        // 独立调度，避免占用原有 Outbox 的定时任务线程。
        timer.scheduleWithFixedDelay(() -> {
            for (Stream stream : streams) {
                stream.update(true);
            }
        }, 10, 10, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() {
        timer.shutdownNow();
        streams.forEach(Stream::close);
    }

    public SseEmitter open(long uid, long id, Jwt jwt) {
        // 在提交 HTTP 响应前校验归属，别人和不存在的记录都返回 404。
        submissions.statusOfMine(uid, id);
        Stream stream = new Stream(uid, id, jwt);
        stream.emitter.onCompletion(stream::forget);
        stream.emitter.onTimeout(stream::close);
        stream.emitter.onError(error -> stream.forget());
        streams.add(stream);
        log.info("SSE_OPEN id={}", id);
        // 登记完成以后再读，补上第一次查询到登记之间的变化。
        stream.update(false);
        return stream.emitter;
    }

    public void changed(long id) {
        for (Stream stream : streams) {
            if (stream.id == id) {
                stream.update(false);
            }
        }
    }

    private final class Stream {
        private final long uid;
        private final long id;
        private final Jwt jwt;
        private final SseEmitter emitter = new SseEmitter(130_000L);
        private String last;
        private int ticks;

        Stream(long uid, long id, Jwt jwt) {
            this.uid = uid;
            this.id = id;
            this.jwt = jwt;
        }

        // 只串行化这一条连接，避免心跳和订阅回调交叉写入、旧查询晚到。
        synchronized void update(boolean tick) {
            if (!streams.contains(this)) return;
            try {
                // HTTP 握手后的写操作不会重新执行 Spring Security 过滤器。
                if (!sessions.active(jwt)) {
                    close();
                    return;
                }
                if (tick) {
                    ticks++;
                    emitter.send(SseEmitter.event().comment("ping"));
                    // 每三轮补查一次，防止 Redis 通知丢失后页面卡住。
                    if (ticks % 3 != 0) return;
                }
                String status = submissions.statusOfMine(uid, id);
                if (!status.equals(last)) {
                    emitter.send(SseEmitter.event().name("status").data(status));
                    last = status;
                    log.info("SSE_SEND id={} status={} source={}", id, status,
                            tick ? "repair" : "snapshot-or-event");
                }
                if (!"PENDING".equals(status) && !"RUNNING".equals(status)) {
                    close();
                }
            } catch (IOException ex) {
                // 网络写失败交给 Servlet 容器完成异步错误处理。
                forget();
            } catch (RuntimeException ex) {
                log.warn("SSE_CHECK_FAILED id={} error={}", id, ex.getClass().getSimpleName());
                close();
            }
        }

        void forget() {
            if (streams.remove(this)) {
                log.info("SSE_CLOSE id={}", id);
            }
        }

        synchronized void close() {
            if (!streams.remove(this)) return;
            log.info("SSE_CLOSE id={}", id);
            emitter.complete();
        }
    }
}
```

### 3.3 这段代码如何避免漏消息？

考虑最危险的一小段时间。

```text
第一次查归属，看到 RUNNING
                  ↘ 这时 B 提交 AC 并广播，A 还没登记连接
连接加入本地集合
登记后第二次查询，直接读到 AC，发送并关闭
```

如果只查一次，恰好错过广播就要等补查。先查归属、登记、再读一次，既能在打开流之前给别人返回 404，也能覆盖这个时间窗口。如果登记后回调和初始读取恰好同时发生，每条 Stream 自己的 synchronized 会让两次“查询并发送”串行。last 只记录该连接已发送的状态，重复通知不会重复刷屏。

客户端首次 GET 详情之后、SSE 握手之前也可能已经判完，所以每次新流必须主动送一个当前快照。把 status 视为一个可以重复读取的值，你就不必依靠事件必须准时到达。

### 3.4 SSE 的线程、生命周期与权限

SseEmitter 允许 Controller 返回后继续写响应，Servlet 异步处理可以释放原来的请求线程。连接仍然占用 socket、内存和异步请求资源，Spring MVC 的实际写操作也可能阻塞。参考 [Spring MVC 异步请求及流式响应](https://docs.spring.io/spring-framework/reference/web/webmvc/mvc-ann-async.html)。

| 时间或条件 | 做什么 |
| --- | --- |
| 刚连接及每次收到广播 | 检查登录状态，查提交状态，变化才发 |
| 约每 10 秒 | 检查 JWT 与 Redis 撤销状态，再写注释心跳 |
| 每 3 次心跳 | 即使没有通知也补查状态，覆盖漏消息和批量超时恢复 |
| 流持续约 130 秒 | 允许 Servlet 异步请求超时结束，前端补查后按需重新建流 |
| 收到任意终态 | 推送一次后 complete，前端停止重连 |
| 用户离开页面或网络断开 | 浏览器 abort，服务端通常等下一次写入或容器回调才发现并清理 |

已开始的 HTTP 响应无法中途把 200 改成 401。第 18 篇的 JwtSessionFilter 只保护握手，后续发送前调用 sessions.active(jwt) 检查 exp、账号版本和撤销状态。检查失败就关闭流。前端下一次补查会走普通 HTTP 认证，401 由已有全局逻辑处理。注销并不会主动撤回已发送或刚通过检查的字节。Jwt 仅保存在对应连接内存中，不写日志、不放在 URL 或 Pub/Sub 消息里。

本章按本地学习规模使用一个并发集合，每次通知扫描本机活跃连接，只为匹配的连接查库。独立心跳线程避免影响 Outbox 定时发送，但慢客户端会拖慢这一轮心跳。连接多时要按 submissionId 索引、限制每用户和每实例连接数、配置有界执行器，按批次补查。本章没有做大规模连接优化，10 秒和 30 秒也不是严格的响应时限。

## 四、每个 Core 如何订阅 Redis？

新建 `config/SubmissionPushConfig.java`。

```java
package com.persimmon.pojbackend.config;

import com.persimmon.pojbackend.service.SubmissionPublisher;
import com.persimmon.pojbackend.service.SubmissionStreams;
import java.nio.charset.StandardCharsets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

@Configuration(proxyBeanMethods = false)
public class SubmissionPushConfig {
    private static final Logger log = LoggerFactory.getLogger(SubmissionPushConfig.class);

    @Bean
    RedisMessageListenerContainer submissionListener(
            RedisConnectionFactory factory, SubmissionStreams streams) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(factory);
        container.addMessageListener((message, pattern) -> {
            String body = new String(message.getBody(), StandardCharsets.UTF_8);
            long id;
            try {
                id = Long.parseLong(body);
            } catch (NumberFormatException ex) {
                log.warn("Ignored invalid submission notification");
                return;
            }
            if (id <= 0) return;
            log.info("SSE_RECEIVE id={}", id);
            streams.changed(id);
        }, new ChannelTopic(SubmissionPublisher.CHANNEL));
        return container;
    }
}
```

已有 Spring Data Redis 提供 RedisConnectionFactory。由 Spring 管理 RedisMessageListenerContainer 的启动、订阅和停止，不在每个浏览器请求里重新创建消费者。每个实例都订阅同一频道，发布者所在实例也会收到自己的消息。不要再额外手动对本机广播。参考 [Spring Data Redis 消息监听容器](https://docs.spring.io/spring-data/redis/docs/current/api/org/springframework/data/redis/listener/RedisMessageListenerContainer.html)。

监听器运行在后台线程，没有浏览器请求的 SecurityContext。连接登记时保存从已认证请求得出的 uid 和 Jwt，回调时用这份上下文重新确认归属。即使有人向频道发了一个正整数，它也只能触发一次受限的状态复查，不能用消息内容直接把 WA 改成 AC。

先启动 Redis 再启动 Core。引入主动订阅之后，Redis 不可达可能导致监听容器启动失败，与之前第一次访问才发现 Redis 离线的情形不同。运行中断开后即使重新订阅成功，断开期间的通知也不会补发。不要为了测试丢消息直接停掉整个 Redis，那会连 JWT 验证一起影响。

## 五、新增受保护的 SSE 接口

修改 `controller/SubmissionController.java`，增加三个 import。

```java
import com.persimmon.pojbackend.service.SubmissionStreams;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
```

从原来的 submissions、limiter 字段到构造器结束整段替换为下列内容。保留后面的 create、listMine、getMine 和 userId 方法，以及第 17 篇限流逻辑。

```java
    private final SubmissionService submissions;
    private final SubmissionRateLimiter limiter;
    private final SubmissionStreams streams;

    public SubmissionController(SubmissionService submissions, SubmissionRateLimiter limiter,
                                SubmissionStreams streams) {
        this.submissions = submissions;
        this.limiter = limiter;
        this.streams = streams;
    }

    @GetMapping(value = "/api/submissions/{id}/events",
            produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> events(
            @PathVariable("id") @Positive long id, JwtAuthenticationToken authentication) {
        SseEmitter emitter = streams.open(userId(authentication), id, authentication.getToken());
        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .header("Cache-Control", "no-store, no-transform")
                .header("X-Accel-Buffering", "no")
                .body(emitter);
    }
```

Controller 在这里使用 Spring MVC 的 SseEmitter，Gateway 仍然使用 WebFlux 转发响应，不要给 Core 引入另一套 Web 框架。新的 GET 需要原有 JWT 认证，无需修改 permitAll。Cache-Control 提醒中间层不要缓存或改变响应，X-Accel-Buffering 是给支持该头的代理的提示，无法保证所有代理都关闭缓冲。

## 六、Gateway 单独转发长连接

打开 `POJbackend/poj-gateway/src/main/resources/application.yml`。现在的 poj-api 匹配 /api/**，其 coreApi 有 3 秒 TimeLimiter。SSE 的响应可能持续几分钟，不能让它和短 API 共用同一套超时及失败统计。找到 spring.cloud.gateway.server.webflux.routes，在原来 - id: poj-api 的**上方**插入一条同级路由。

```yaml
            - id: poj-submission-events
              order: -10
              uri: "${POJ_SSE_URI:lb://poj-core}"
              predicates:
                - Path=/api/submissions/{id}/events
                - Method=GET
```

保留原来的 poj-api 和下面所有熔断配置。order 值更小的路由先匹配，优先命中 GET /api/submissions/{id}/events，普通详情 GET /api/submissions/{id} 及 POST 提交继续经过原来的熔断器。没有给整个 Gateway 关闭超时。若以后额外设置了全局响应超时或上游 Nginx 空闲超时，还需要逐层检查。参考 [Gateway 的路由超时配置](https://docs.spring.io/spring-cloud-gateway/reference/spring-cloud-gateway-server-webflux/http-timeouts-configuration.html)。

默认 uri 为 lb://poj-core，沿用 Eureka。POJ_SSE_URI 只用来做第九节的定向实验，可通过 Gateway 进程的环境变量临时覆盖，不从浏览器参数取目标地址。

## 七、浏览器按帧读取 SSE

本节和下一节都在 POJfrontend 下操作。只改提交详情页，“我的提交”列表依然按用户操作加载，不为每一行创建一条长连接。

### 7.1 修改 src/api/http.ts 中的一行

原来的 request 会在 new Headers(init.headers) 后无条件执行 `headers.set('Accept', 'application/json')`，覆盖调用者的 Accept。只把这一行换成以下代码。

```ts
  if (!headers.has('Accept')) headers.set('Accept', 'application/json')
```

普通 requestJson 仍默认请求 JSON，SSE 可以自行指定 text/event-stream。保留原有 Bearer 注入、401 回调和 ApiError 逻辑。握手时复用 request 而非 requestJson，否则会等响应结束后把所有事件当作一段 JSON，既不实时也无法解析。

### 7.2 新建 src/api/submissionEvents.ts

```ts
import { request } from './http'
import type { SubmissionStatus } from './types'

const statuses: SubmissionStatus[] = [
  'PENDING', 'RUNNING', 'AC', 'WA', 'CE', 'RE', 'TLE', 'OLE', 'SYSTEM_ERROR',
]

export function inProgress(status: SubmissionStatus | undefined) {
  return status === 'PENDING' || status === 'RUNNING'
}

// 针对本项目约定的 status 事件，支持 LF、CRLF、注释和跨网络包的分帧。
function parseFrame(frame: string): SubmissionStatus | undefined {
  const lines = frame.split(/\r?\n/)
  const event = lines.find(line => line.startsWith('event:'))?.slice(6).trim()
  if (event !== 'status') return
  const value = lines.find(line => line.startsWith('data:'))?.slice(5).trim()
  const status = statuses.find(item => item === value)
  if (!status) throw new Error('无法识别判题状态')
  return status
}

export async function watchSubmission(
  id: string,
  token: string,
  signal: AbortSignal,
  onStatus: (status: SubmissionStatus) => void,
) {
  // 外层控制页面生命周期，内层只控制这一条流和空闲超时。
  const stream = new AbortController()
  const stop = () => stream.abort()
  if (signal.aborted) return
  signal.addEventListener('abort', stop, { once: true })
  let timer: number | undefined
  function resetTimer() {
    window.clearTimeout(timer)
    timer = window.setTimeout(stop, 25000)
  }

  resetTimer()
  try {
    const response = await request(`/api/submissions/${encodeURIComponent(id)}/events`, {
      token,
      headers: { Accept: 'text/event-stream' },
      cache: 'no-store',
      signal: stream.signal,
    })
    if (!response.body || !response.headers.get('Content-Type')?.startsWith('text/event-stream')) {
      throw new Error('未收到事件流')
    }

    const reader = response.body.getReader()
    const decoder = new TextDecoder()
    let buffer = ''
    try {
      while (!stream.signal.aborted) {
        const { value, done } = await reader.read()
        if (done) break
        resetTimer() // 收到注释心跳也说明链路仍有数据到达。
        buffer += decoder.decode(value, { stream: true })
        const frames = buffer.split(/\r?\n\r?\n/)
        buffer = frames.pop() ?? ''
        if (buffer.length > 4096) throw new Error('事件帧过长')
        for (const frame of frames) {
          const status = parseFrame(frame)
          if (!status) continue
          onStatus(status)
          if (!inProgress(status)) return
        }
      }
    } finally {
      reader.releaseLock()
    }
  } finally {
    window.clearTimeout(timer)
    signal.removeEventListener('abort', stop)
    stop()
  }
}
```

### 7.3 逐个拆解几个陌生的 API

**第一步，等待响应头。** await request(...) 拿到 Response 时，正文仍可能在传输。检查 Content-Type，避免代理返回 HTML 页面却误认为握手成功。

**第二步，读取字节。** response.body 是 ReadableStream。reader.read() 每次返回一段 Uint8Array 和 done 标志。网络分块没有义务与 SSE 帧对齐。例如：

```text
第一块  "event:status\ndata:RUN"
第二块  "NING\n\n:ping\n\nevent:status\ndata:A"
第三块  "C\n\n"
```

第一次还没有空行，整段留在 buffer。第二次补全 RUNNING，处理心跳，再留下不完整的 A。第三次才得到 AC。TextDecoder 的 stream 选项让跨块的 UTF-8 字符不至于被拆坏。split 同时兼容 LF 和 CRLF，pop 保存最后一个未闭合片段。参考 [MDN Fetch 流式读取](https://developer.mozilla.org/en-US/docs/Web/API/Fetch_API/Using_Fetch#streaming_the_response_body)。

**第三步，约束协议范围。** 这里的解析器只服务于当前 Core 产生的单行 status 事件，不实现多行 data、id、retry 或通用的断点续传。parseFrame 只接受已有状态枚举。以后若后端增加新状态，记得同步检查 src/api/types.ts、这里的 statuses 和 submissionStatusLabel。

**第四步，分清两次取消的作用域。** 外层 signal 表示整个详情页生命周期，切换提交、点击重试或卸载页面时取消。内层 stream 只管理当前这一次连接。若 25 秒连一个心跳都没读到，就中断这次流，但允许页面继续做详情补查。收到终态后 return 也会执行 finally，清理读锁、计时器和事件监听器。注意本方法 await 到流结束才返回，不能让页面一直处于“正在读取提交”的 loading 状态。

## 八、把 SubmissionDetailView.vue 的轮询改成推送

打开 `src/views/SubmissionDetailView.vue`。你当前文件里已有 submissionId、listQuery、submissionListQuery、status 等计算属性。保留它们和原有导航、元数据、源码显示。

### 8.1 调整 import 和常量

把原来的 `import type { SubmissionDetail, SubmissionStatus } from '../api/types'` 改成以下两行，去掉 `const POLL_DELAY_MS = 1500`。原来的 ApiError、requestJson 等其他 import 都保留。

```ts
import type { SubmissionDetail } from '../api/types'
import { watchSubmission, inProgress as isInProgress } from '../api/submissionEvents'
```

### 8.2 替换整个旧轮询逻辑

从原来的 `function isInProgress(...)` 开始，到 script 结束标签之前的所有内容，换成下面这段。保留 script 结束标签。不要让两个 watch 同时运行。

```ts
const connection = ref('')

watch(
  [submissionId, retryCount, () => auth.token],
  ([id, , token], _oldValues, onCleanup) => {
    detail.value = null
    error.value = ''
    connection.value = ''
    loading.value = false
    if (!token || !id) return

    const controller = new AbortController()
    const signal = controller.signal
    const current = () => !signal.aborted && auth.token === token
    let timer: number | undefined
    let failures = 0
    onCleanup(() => {
      controller.abort()
      window.clearTimeout(timer)
    })

    async function refresh() {
      if (!current() || !token) return
      loading.value = detail.value === null
      try {
        // 初次进入、断线重连和降级轮询统一走这次权威查询。
        const data = await requestJson<SubmissionDetail>(
          `/api/submissions/${encodeURIComponent(id)}`,
          { token, signal, cache: 'no-store' },
        )
        if (!current()) return
        detail.value = data
      } catch (err) {
        if (!current()) return
        if (err instanceof ApiError && (err.status === 404 || err.status === 400)) {
          detail.value = null
          error.value = '该提交不存在或当前账号无法查看。'
        } else {
          error.value = '暂时无法查询提交，请点击重试。'
        }
        return
      } finally {
        if (current()) loading.value = false
      }

      if (!isInProgress(detail.value.submission.status)) return

      if (failures >= 3) {
        connection.value = '实时连接暂不可用，每 5 秒查询一次。'
        timer = window.setTimeout(() => void refresh(), 5000)
        return
      }

      connection.value = '正在连接实时判题服务…'
      const started = Date.now()
      try {
        await watchSubmission(id, token, signal, next => {
          if (!current() || !detail.value) return
          detail.value.submission.status = next
          connection.value = '实时连接已建立，等待判题完成。'
        })
      } catch (err) {
        if (!current()) return
        if (err instanceof ApiError && err.status === 404) {
          detail.value = null
          error.value = '该提交不存在或当前账号无法查看。'
          return
        }
        // 其他流错误和未到终态的正常 EOF 都走下面的补查。
      }
      if (!current() || !isInProgress(detail.value?.submission.status)) return

      // 持续超过 30 秒的连接结束视为正常轮换，不累计成连续短失败。
      failures = Date.now() - started >= 30000 ? 0 : failures + 1
      const delay = failures >= 3 ? 5000 : failures === 2 ? 2000 : 1000
      connection.value = failures >= 3
        ? '实时连接暂不可用，每 5 秒查询一次。'
        : '连接中断，正在准备补查…'
      timer = window.setTimeout(() => void refresh(), delay)
    }

    void refresh()
  },
  { immediate: true },
)
```

### 8.3 在模板中展示连接状态

找到原来的“判题完成后会自动更新。”所在段落，整行换成下面这一行。原有的错误提示和重试按钮继续使用 retryCount。

```vue
<p v-if="isInProgress(status) && !error" class="task-meta">{{ connection }}</p>
```

现在有三条不同的恢复路径，注意它们各自解决什么问题。

| 情形 | 触发机制 | 用户看到什么 |
| --- | --- | --- |
| Redis 漏了一次消息，HTTP 还在 | Core 每三次心跳重新读 MySQL | 状态可能延迟约 30 秒补上 |
| SSE 断开、到期或长时间无数据 | Fetch 结束，前端延迟后先 GET 详情，再决定是否重连 | 已经判完就直接显示结果，未判完才重连 |
| 连续三次短连接失败，普通详情仍可用 | 降级为每 5 秒查一次详情 | 提示正在定期查询，终态后停下 |

首次短失败后约 1 秒补查，第二次约 2 秒，第三次进入 5 秒轮询。持续至少 30 秒的连接关闭后按正常轮换处理。降级期间重新进入详情页或刷新浏览器可再次尝试 SSE。若普通详情也失败，就停止自动重试并显示原来的手动重试按钮，避免两个接口同时故障时不断发请求。若接口返回 401，沿用第 18、19 篇的全局注销处理。

这条链路中最重要的一行是更新 `detail.value.submission.status`，其余字段继续使用首次返回的内容。不要对每个事件又请求一次带源码的详情。后端在事件发生时已经查询过权威状态。

## 九、实验一，明确让 A 持有连接、B 写入结果

正常的 lb://poj-core 会动态选择实例，只启动两台 Core 并不能证明跨实例推送成功。这里临时控制两条路径，实验结束后恢复。

| 进程 | 端口和设置 | 实验职责 |
| --- | --- | --- |
| Core A | 8080，关闭本进程的 Eureka 注册 | 只通过 Gateway 的实验 SSE 固定地址接收流 |
| Core B | 8081，正常注册到 Eureka | 普通 API、Judge 领取和回报 |
| Gateway | 8088，只覆盖新 SSE 路由的 uri | 普通 API 仍通过 Eureka 找 B |
| Judge | 沿用 @LoadBalanced RestClient | 发现唯一注册的 B，执行真实判题 |
| Redis | 两个 Core 都订阅同一个频道 | 把 B 发出的 ID 通知 A |

### 9.1 启动顺序

先等已有判题工作完成，正常停止旧 Judge、旧 Core 和 Gateway。正常启动本地 MySQL、RabbitMQ、Docker Desktop、Redis 和 Eureka。确保 Eureka 页面上没有以前的 POJ-CORE 残留实例，必要时在本地实验环境重新启动 Eureka，等注册表稳定。先不要启动 Judge，留出观察 PENDING 和心跳的时间。

```powershell
Set-Location E:\Projects\POJ\POJbackend
docker exec poj-redis redis-cli PING
mvn -pl poj-core,poj-gateway -DskipTests package
```

确认 PONG、BUILD SUCCESS。下列每段常驻命令各用一个独立 PowerShell 窗口。

**窗口 A，专门接收 SSE。**

```powershell
Set-Location E:\Projects\POJ\POJbackend\poj-core
java -jar .\target\poj-core-0.0.1-SNAPSHOT.jar --server.port=8080 --eureka.client.register-with-eureka=false
```

**窗口 B，正常注册。**

```powershell
Set-Location E:\Projects\POJ\POJbackend\poj-core
java -jar .\target\poj-core-0.0.1-SNAPSHOT.jar --server.port=8081
```

在 `http://127.0.0.1:8761` 查看 POJ-CORE，只有 B 的 8081 应出现在注册表中。两个 Core 共用第 18 篇的 JWT 签名密钥和 Redis 登录状态。接着在另一个窗口检查订阅数。

```powershell
docker exec poj-redis redis-cli PUBSUB NUMSUB poj:dev:submission:changed:v1
```

正常看到频道名和 2。它统计的是订阅这个频道的 Redis 客户端数，不是页面数。打开更多浏览器页面不会增加这个数。

**窗口 Gateway，只有这个进程设置临时环境变量。**

```powershell
Set-Location E:\Projects\POJ\POJbackend\poj-gateway
$env:POJ_SSE_URI = 'http://127.0.0.1:8080'
java -jar .\target\poj-gateway-0.0.1-SNAPSHOT.jar
```

不要把 Judge 的 core-base-url 直接改成 127.0.0.1。当前 Judge 使用 @LoadBalanced RestClient，保留 http://poj-core，由 Eureka 的唯一注册实例保证走 B。等 Gateway 拉到注册表后再登录。

**窗口 Vue。**

```powershell
Set-Location E:\Projects\POJ\POJfrontend
npm run build
npm run dev
```

### 9.2 先确认这是长连接

1. 打开 Vite 地址并登录，进入一道已发布的题目。打开浏览器开发者工具 Network，筛选 submissions。提交一份正常 Java 代码，沿用第 17 篇的频率限制，做一次即可。
2. 前端跳到提交详情页，记下真实提交编号。此时 Judge 没运行，预期一条详情 GET 已完成，另一条以 /events 结尾的请求仍在接收响应。请求头 Accept 应为 text/event-stream，响应类型同样为 text/event-stream。不要展示或拷贝带 JWT 的请求头截图。
3. 等待至少 12 秒，观察 A 日志中 SSE_OPEN 和 SSE_SEND PENDING。页面保持 PENDING，超过 3 秒连接也不该被 coreApi 终止。Network 里不再每 1.5 秒发一次详情 GET。使用 Fetch 的浏览器未必有 EventStream 标签，可通过日志或下面的命令查看实际帧。
4. 可再打开同一提交的另一个详情页，用同一账号登录。两个页面都应该能收结果。第 19 篇的 sessionStorage 按标签页隔离，必要时重新登录。另一个账号即使知道这个编号也不应该看到状态和源码。

### 9.3 可选，直接在 PowerShell 中逐行读流

如果浏览器没有显示每个分块，使用同一账号再开一条连接。先保持 Judge 停止。下面的 HttpClient 使用 ResponseHeadersRead，收到响应头后马上读行。默认等整个响应下载完成的请求方式会让你误以为实时推送失效。不要在命令行参数中直接粘贴 JWT。

```powershell
Add-Type -AssemblyName System.Net.Http
$base = 'http://127.0.0.1:8088'
$submissionId = [long](Read-Host '输入本次测试的提交编号')
$cred = Get-Credential -Message '输入该提交所属的 POJ 测试账号'
$client = [System.Net.Http.HttpClient]::new()
$client.Timeout = [TimeSpan]::FromSeconds(12)
$reply = $null
$reader = $null
try {
    $body = @{ username = $cred.UserName; password = $cred.GetNetworkCredential().Password } | ConvertTo-Json -Compress
    $login = Invoke-RestMethod -Method Post -Uri "$base/api/auth/login" -ContentType 'application/json; charset=utf-8' -Body ([Text.Encoding]::UTF8.GetBytes($body)) -ErrorAction Stop
    if (-not $login.accessToken) { throw '缺少 accessToken' }
    $client.DefaultRequestHeaders.Authorization = [Net.Http.Headers.AuthenticationHeaderValue]::new('Bearer', $login.accessToken)
    $client.DefaultRequestHeaders.Accept.ParseAdd('text/event-stream')
    $uri = "$base/api/submissions/$submissionId/events"
    $reply = $client.GetAsync($uri, [Net.Http.HttpCompletionOption]::ResponseHeadersRead).GetAwaiter().GetResult()
    Write-Output "HTTP $([int]$reply.StatusCode) $($reply.Content.Headers.ContentType)"
    if ($reply.IsSuccessStatusCode) {
        $stream = $reply.Content.ReadAsStreamAsync().GetAwaiter().GetResult()
        $reader = [IO.StreamReader]::new($stream, [Text.Encoding]::UTF8)
        while ($true) {
            $line = $reader.ReadLine()
            if ($null -eq $line) { break }
            if ($line.Length -gt 0) { Write-Output "$(Get-Date -Format HH:mm:ss) $line" }
        }
    }
} finally {
    if ($reader) { $reader.Dispose() }
    if ($reply) { $reply.Dispose() }
    $client.Dispose()
    Remove-Variable cred, body, login, client, stream, reader, reply -ErrorAction SilentlyContinue
}
```

空行已经被脚本过滤。连接正常时能看到 event:status、data:PENDING 和 :ping。脚本不会自动重连，若等到 130 秒结束，可重新运行。用另一名普通测试用户访问同一 ID 应得到 404。使用已完成的本人提交则应收到一次终态后结束。

### 9.4 现在启动 Judge

```powershell
Set-Location E:\Projects\POJ\POJbackend
mvn -pl poj-judge spring-boot:run
```

登录与提交前已经启动的两个 Core 都订阅了频道。Judge 取得 Eureka 注册表后会领取 RabbitMQ 中的待判任务，或通过原来的补领逻辑处理。对照同一个提交 ID 查看以下证据。

| 位置 | 应观察到的内容 |
| --- | --- |
| B 的日志 | 领取与回报成功后各一次 SSE_PUBLISH，通常 receivers=2 |
| A、B 的日志 | 都能看到 SSE_RECEIVE |
| A 的日志 | 之前已有 SSE_OPEN，之后有 SSE_SEND，最终 SSE_CLOSE |
| 浏览器 | 当前提交从等待状态进入终态，源码还在，/events 结束，不再继续请求 |
| B 的日志 | 若只有 A 持连接，B 收到广播也不会为该页面执行 SSE_SEND |

不要依赖跨进程日志的打印先后顺序。Redis 已经将消息发给 A 后，B 的 convertAndSend 才返回并打印日志是可能的。若判题特别快，只看到 PENDING → AC 也正确。确认终态来自 source=snapshot-or-event 而不是 source=repair，结合 A 的 SSE_RECEIVE 和没有新的 SSE_OPEN，才能判断本轮由实时通知触发。

## 十、再做两个短实验，理解失败时发生了什么

### 10.1 重复消息不会改变判题结果

在 Judge 暂停、另一条测试提交仍处于 PENDING 且页面已经连上时执行下面的命令。仅限本地 dev 频道，输入真实测试提交编号。无需向数据库伪造结果。

```powershell
$testId = [long](Read-Host '输入正在等待的测试提交编号')
docker exec poj-redis redis-cli PUBLISH poj:dev:submission:changed:v1 "$testId"
docker exec poj-redis redis-cli PUBLISH poj:dev:submission:changed:v1 "$testId"
```

A 能看到两次 SSE_RECEIVE，数据库状态没变，last 仍是 PENDING，因此不会连续发送重复的状态。没有新增提交，没有新增判题任务，也不改变排行榜。手动 PUBLISH 只证明频道和监听器工作，不能替代 9.4 的真实事务验证。

### 10.2 断线时如何补查？

保持 B 和 Gateway 运行，在测试提交仍处于 PENDING 时，只停止 A。普通详情通过 Eureka 仍能访问 B，/events 则暂时不可用。页面应该看到准备补查，连续短失败后退到 5 秒轮询。启动 Judge，即使 A 仍离线，下一轮详情查询也应该显示终态。重新启动 A 后，刷新页面或对新提交重新测试推送。

如果想单独观察**流还在，通知没来的情况**，可以做下面的可选实验。只在本地，把 SubmissionPublisher.publish 方法开头临时加入下面一行，重新打包，并让负责回报的 B 使用这个开关启动。A 仍运行正常版本，保证测试时只有 B 注册在 Eureka。

```java
// 仅实验用，模拟数据库提交成功但广播缺失。
if (Boolean.getBoolean("poj.lab.skipPublish")) return;
```

```powershell
Set-Location E:\Projects\POJ\POJbackend\poj-core
java "-Dpoj.lab.skipPublish=true" -jar .\target\poj-core-0.0.1-SNAPSHOT.jar --server.port=8081
```

替换 Jar 前先停止使用这个文件的进程。重复“暂停 Judge → 创建提交并等流连上 → 启动 Judge”。数据库里的状态已经结束，A 没有收到广播，但每三次心跳会补查一次，正常将看到 source=repair。测试结束后删掉临时 if 并重新打包。

### 10.3 恢复正常部署

1. 正常停止实验进程，尤其是使用定向 uri 的 Gateway 和关闭注册的 A。若做了跳过广播实验，确认已删除测试开关代码。
2. 在设置过环境变量的原 Gateway 窗口执行下列命令，或直接关闭该窗口并在干净的新窗口启动。不要把实验地址写入长期配置。

```powershell
Remove-Item Env:POJ_SSE_URI -ErrorAction SilentlyContinue
Set-Location E:\Projects\POJ\POJbackend
mvn -pl poj-core,poj-gateway -DskipTests package
```

3. 按原方法启动 Core，去掉 A 的 --eureka.client.register-with-eureka=false，也去掉 B 的实验 JVM 参数。确认 Eureka 显示预期的实例集合。Gateway 正常启动后，新路由使用 lb://poj-core。Judge 沿用原启动命令。
4. 再提交一份代码。真实环境中，连接可能与回报落在同一实例，也可能分开。两种情况都应该工作。实验用的高频 SSE_RECEIVE、SSE_SEND 日志以后可以降为 debug。

## 十一、排查表

| 现象 | 先看哪里 |
| --- | --- |
| 原详情正常，流返回 406 或不是 text/event-stream | 检查 http.ts 是否还无条件覆盖 Accept，Controller 的 produces 是否正确 |
| 401 | 确认请求有 Bearer，A、B 共用签名密钥、签发者及 Redis，使用未注销的当前令牌 |
| 404 | 核对提交 ID 和用户归属，确认两个 Core 都包含新 Controller |
| 刚好约 3 秒就断 | 检查路由 order、缩进、是否重启新版 Gateway，是否命中了原来的 CircuitBreaker |
| 页面只在最后一次性更新 | 确认前端用 getReader，检查中间代理缓冲和压缩，直接请求 A 对比 |
| B 发布成功但 A 没收到 | 检查 NUMSUB、频道名、两个 Core 的 Redis 地址和 A 的监听容器启动日志 |
| A 有 RECEIVE 没有 SEND | 检查本机是否持有该 ID 的连接，状态是否真的变了，是否已终态或令牌失效 |
| 切页后仍有很多请求 | 确认移除了旧 watch、onCleanup 取消了 fetch 和计时器，服务端可能要等下一次写入才能感知断开 |
| 偶尔出现 503 后没有自动重连 | 如果连普通 GET 也失败，本章设计为手动重试。检查 Redis 认证、Eureka 注册、Gateway 熔断状态 |
| 同一用户打开很多标签页后请求排队 | 浏览器对同源 HTTP/1.1 并发连接有限制。只给正在查看的未完成提交建流，更多页面可考虑单用户多路复用 |

## 十二、学完后应该能讲清楚什么？

- RabbitMQ 让任务被领取和执行，Redis Pub/Sub 让在线 Core 得知某条记录可能变化。它们的可靠性要求不同。
- SSE 打开的是一条持续返回内容的 HTTP 响应。负载均衡只选这条连接的接收实例，跨实例广播负责通知它。
- 事务提交后发布、登记后再次查询、定时补查、断线先查详情分别保护不同的时间窗口。任何一条广播都不承担保存最终结果的责任。
- 长连接改变了认证与资源管理方式。连接建立、持续校验、客户端取消、超时、终态释放都需要代码负责。

最后尝试拔掉推送链路，保留普通 API。如果用户仍能通过补查看到 MySQL 里的正确结果，就说明你已经把“结果是否正确”和“用户多快看到结果”分开设计了。
