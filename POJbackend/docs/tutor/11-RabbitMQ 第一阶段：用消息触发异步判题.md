# RabbitMQ 第一阶段：用消息触发异步判题

先想象一个场景。现在你提交了代码，数据库已经出现一行 `PENDING`，Judge 却可能要等下一次定时轮询才开始工作。反过来，即使一整晚没人提交，空闲的 Judge 也会大约每秒向 Core 发一次 HTTP 请求。Core 还要执行过期检查和待判查询。

这次我们把**有新提交时的通知**交给 RabbitMQ。正常情况下，有人提交，Judge 就收到一条消息。数据库继续记录每份提交的状态，现有 HTTP 接口负责领取和回报。完成后你可以把 Judge 停掉，亲眼看见消息在队列里积压，再启动 Judge，看它逐条处理。

本文基于当前的 Maven 多模块项目、Java 21、Spring Boot 4.2.0。后端命令从 `E:\Projects\POJ\POJbackend` 执行，PowerShell 示例兼容 Windows PowerShell 5.1 和 PowerShell 7。建议先用一个 Core、一个 Judge 做实验。

## 一、先弄清楚一条消息在 POJ 里代表什么

### 1. 提交 42 的完整过程

```mermaid
sequenceDiagram
    participant U as 前端经 Gateway
    participant C as Core
    participant M as MySQL
    participant R as RabbitMQ
    participant J as Judge
    U->>C: POST /api/problems/7/submissions
    C->>M: 写入提交 42，状态 PENDING
    M-->>C: 提交事务成功
    par 返回提交信息
        C-->>U: 201，提交 ID 42
    and 提交后异步通知
        C->>R: 向队列发送文本 42
    end
    R->>J: 投递消息 42
    J->>C: POST /internal/judge/tasks/claim?submissionId=42
    C->>M: 仅将 ID 42 且 PENDING 的记录改为 RUNNING
    C-->>J: 200，源码、限制、用例、claimToken
    J->>J: Docker 编译与评测
    J->>C: PUT /internal/judge/tasks/42/result
    C->>M: 核对 claimToken 后写入终态
    C-->>J: 204
    J-->>R: 监听方法正常返回，容器发送 ACK
```

这里有三个容易混淆的“完成”。

| 信号 | 谁发给谁 | 具体含义 |
| --- | --- | --- |
| HTTP 201 | Core → 浏览器 | 提交已保存，用户拿到了提交 ID |
| 回报 HTTP 204 | Core → Judge | Core 已接受本次结果，或确认这次重复回报与原结果一致 |
| 消费者 ACK | Judge 的监听容器 → RabbitMQ | 这条消息已处理，队列可以移除它 |

消息正文只放十进制字符串，例如 `42`。源码和隐藏用例继续通过受服务令牌保护的领取接口获取。即使有人重复投递 `42`，Core 也只允许从 PENDING 成功领取一次。这是本轮处理重复消息的基础。

### 2. 为什么保留一个低频定时任务

MySQL 和 RabbitMQ 是两个独立进程。假如 Core 刚提交数据库事务就意外退出，消息可能还没发出去。也可能用户提交时 RabbitMQ 恰好暂时不可用。此时数据库中的 PENDING 记录就是恢复依据。

本轮使用两条路径。

- 正常路径由消息驱动。收到 `42` 就尝试领取 42。
- 补偿路径每次运行结束后等待 30 秒，再调用一次原来的无参领取接口，尝试取最早的待判提交。它还会触发 Core 原有的过期检查。旧版本留下的 PENDING 也能处理。

这项取舍使第一轮无需改表、无需新增服务。代价是消息中断期间，单个 Judge 每轮仅补领一份，积压清理较慢。30 秒是调度间隔，实际等待还受评测用时和队列积压影响。后面可以再学习事务发件箱（Outbox）和发布确认。

## 二、在 Docker Desktop 中启动 RabbitMQ

### 1. 创建本机配置

先在仓库最外层 `E:\Projects\POJ\.gitignore` 增加下面一行，保存后再创建配置文件。

```gitignore
/POJbackend/rabbit-local.properties
```

接下来在 `POJbackend/` 执行一次以下脚本。它生成随机密码，并把用户名和密码写进新的本地文件。使用同一个文件给 Docker 和两个 Spring Boot 应用提供配置。现有的 `judge-local.properties` 继续保存 HTTP 服务令牌。

```powershell
git check-ignore --quiet -- rabbit-local.properties
if ($LASTEXITCODE -ne 0) { throw '请先保存仓库根目录的 .gitignore 规则' }
if (Test-Path -LiteralPath '.\rabbit-local.properties') {
    throw '配置文件已存在，请直接复用原文件'
}

$randomBytes = New-Object byte[] 24
$generator = [Security.Cryptography.RandomNumberGenerator]::Create()
try {
    $generator.GetBytes($randomBytes)
    $rabbitPassword = [BitConverter]::ToString($randomBytes).Replace('-', '')
    @(
        'RABBITMQ_DEFAULT_USER=poj'
        "RABBITMQ_DEFAULT_PASS=$rabbitPassword"
    ) | Set-Content -LiteralPath '.\rabbit-local.properties' -Encoding ascii
} finally {
    $generator.Dispose()
    Remove-Variable randomBytes, rabbitPassword, generator -ErrorAction SilentlyContinue
}
```

这里用两个简单的 `KEY=VALUE`，Docker 可以用 `--env-file` 读取，Spring Boot 也可以把它当作 properties 配置导入。密码用十六进制，减少两种格式对特殊字符解释不同的问题。这个账户仅用于本机学习。

### 2. 首次创建容器

启动 Docker Desktop，确认使用 Linux 容器。下面的 `docker run` 只执行一次，整条命令放在同一行，避免 PowerShell 续行符带来的问题。

```powershell
docker info --format '{{.OSType}}'
docker run -d --name poj-rabbit --hostname poj-rabbit --env-file .\rabbit-local.properties -p 127.0.0.1:5672:5672 -p 127.0.0.1:15672:15672 -v poj-rabbit-data:/var/lib/rabbitmq rabbitmq:4-management
```

| 参数 | 在本机的用途 |
| --- | --- |
| `rabbitmq:4-management` | 使用带管理页面的 RabbitMQ 4 镜像 |
| `--name poj-rabbit` | 后续启动、停止、查看日志都用这个容器名 |
| `--hostname poj-rabbit` | 固定容器内主机名，便于 RabbitMQ 复用同一节点的数据 |
| `5672` | Java 应用建立 AMQP 连接的端口 |
| `15672` | 浏览器访问管理页面的 HTTP 端口 |
| `poj-rabbit-data` | Docker 命名卷，保存 RabbitMQ 节点数据 |

等容器完成初始化后检查运行状态。

```powershell
docker exec poj-rabbit rabbitmq-diagnostics -q ping
```

浏览器打开 [RabbitMQ 管理页面](http://127.0.0.1:15672/)，用户名为 `poj`，密码见本机新文件中 `RABBITMQ_DEFAULT_PASS=` 后面的值。先认识 **Connections**、**Channels**、**Exchanges**、**Queues and Streams** 这几个页面。刚启动时还看不到我们的业务队列，等后面的 Spring 应用声明队列。

以后已经创建过容器，执行 `docker start poj-rabbit` 即可。若提示容器名冲突，先用 `docker ps -a --filter name=poj-rabbit` 查它的状态。初始化账户在首次创建空数据库时生效，修改本地文件本身不会同步更新已有节点里的密码。[RabbitMQ 官方 Docker 启动示例](https://www.rabbitmq.com/docs/download)

## 三、Core 和 Judge 各接入一次 Spring AMQP

### 1. 两个模块的 POM 分别添加同一个依赖

打开 `poj-core/pom.xml` 和 `poj-judge/pom.xml`，在各自普通的 `<dependencies>` 中加入下面这项。刷新 IDEA 的 Maven 项目。

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-rabbitmq</artifactId>
</dependency>
```

注意项目版本。Spring Boot 4.2 将 AMQP 的支持按协议和客户端拆分了。本文使用经典 AMQP 0-9-1、`RabbitTemplate` 和 `@RabbitListener`，对应 `spring-boot-starter-rabbitmq`。许多旧教程里的 `spring-boot-starter-amqp` 在 Boot 4.2 对应通用 AMQP 1.0，直接照搬会碰到类和配置对不上的问题。[Spring Boot 4.2 AMQP 官方说明](https://docs.spring.io/spring-boot/reference/messaging/amqp.html)

### 2. 修改 Core 的配置文件

打开 `poj-core/src/main/resources/application.yml`。在已有的 `spring.config.import` 列表末尾增加一项，并在 `spring` 下新增 `rabbitmq`。以下是合并后的相关部分，保留同一层原有的 `application`、`datasource` 等配置。每个文件只写一个顶层 `spring:`。

```yaml
spring:
  config:
    import:
      - "optional:file:./.env[.properties]"
      - "optional:file:../judge-local.properties"
      - "optional:file:../rabbit-local.properties"
  rabbitmq:
    host: 127.0.0.1
    port: 5672
    username: ${RABBITMQ_DEFAULT_USER}
    password: ${RABBITMQ_DEFAULT_PASS}
    connection-timeout: 3s
```

### 3. 修改 Judge 的配置文件

打开 `poj-judge/src/main/resources/application.yml`，把原有的 `spring.config.import` 单行字符串改成列表，再加上 `spring.rabbitmq`。保留 `spring.main`、`spring.cloud`、Eureka 和 Docker 等配置，特别是上轮修好的 `auto-registration.enabled: false`。

```yaml
spring:
  config:
    import:
      - "optional:file:../judge-local.properties"
      - "optional:file:../rabbit-local.properties"
  rabbitmq:
    host: 127.0.0.1
    port: 5672
    username: ${RABBITMQ_DEFAULT_USER}
    password: ${RABBITMQ_DEFAULT_PASS}
    connection-timeout: 3s
    listener:
      type: simple
      simple:
        acknowledge-mode: auto
        concurrency: 1
        max-concurrency: 1
        prefetch: 1
        default-requeue-rejected: false
```

`concurrency: 1` 让本机先只有一个消费线程。`prefetch: 1` 让这个消费者每次最多持有一条尚未确认的投递，适合 Docker 评测这种耗时任务。另一个线程可能来自补偿定时器，后面还要让两个入口串行进入判题逻辑。

`acknowledge-mode: auto` 由 Spring 监听容器管理确认。监听方法正常返回时容器发送 ACK，抛出异常时走失败处理。这里关闭了异常后的默认重新入队，避免格式错误或 Core 故障引起同一条消息立即反复投递。当前没有配置死信队列，被拒绝且不重入队的通知会被丢弃。数据库中仍是 PENDING 的任务由低频补领处理。[Spring AMQP 监听容器参数](https://docs.spring.io/spring-amqp/reference/amqp/containerAttributes.html)

### 4. 两边声明同一个持久化队列

在 Core 新建 `poj-core/src/main/java/com/persimmon/pojbackend/config/JudgeQueueConfig.java`。

```java
package com.persimmon.pojbackend.config;

import org.springframework.amqp.core.Queue;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;

@Configuration(proxyBeanMethods = false)
@EnableAsync
public class JudgeQueueConfig {
    public static final String QUEUE = "poj.judge.pending";

    @Bean
    Queue judgePendingQueue() {
        // durable=true，队列定义可以在 Broker 重启后恢复。
        return new Queue(QUEUE, true);
    }
}
```

在 Judge 新建 `poj-judge/src/main/java/com/persimmon/pojjudge/config/JudgeQueueConfig.java`。

```java
package com.persimmon.pojjudge.config;

import org.springframework.amqp.core.Queue;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class JudgeQueueConfig {
    public static final String QUEUE = "poj.judge.pending";

    @Bean
    Queue judgePendingQueue() {
        return new Queue(QUEUE, true);
    }
}
```

两个模块是独立应用。两边都声明，先连上 RabbitMQ 的一方就可以创建队列。在同一个虚拟主机下，同名且参数一致的队列声明可以重复执行。这里使用默认虚拟主机 `/`。Spring Boot 自动配置的管理组件会在建立连接时声明队列，Core 可能直到第一次发消息时才建立连接。

消息通过 RabbitMQ 内置的默认交换机发送。它的名字是空字符串 `""`，每个声明的队列会自动以自己的队列名作为路由键绑定到这个交换机。所以本轮只需要声明队列，不必另外创建交换机和绑定。

```text
RabbitTemplate → 默认交换机 "" → 路由键 poj.judge.pending → 同名队列 → Judge
```

连接是应用与 Broker 之间的网络连接，Channel 是同一条连接上的逻辑通信通道，发送、消费、确认都在 Channel 上操作。Spring 负责复用这些资源。RabbitMQ 是单独启动的中间件，Core 和 Judge 通过 5672 直接连接它。[默认交换机与路由键](https://www.rabbitmq.com/docs/exchanges#default)

## 四、Core 在数据库事务提交后发送消息

### 1. 定义应用内部事件

新建 `poj-core/src/main/java/com/persimmon/pojbackend/service/SubmissionQueued.java`。

```java
package com.persimmon.pojbackend.service;

// 这个事件只在 Core 进程内传递，稍后由监听器转换为 RabbitMQ 文本消息。
public record SubmissionQueued(long submissionId) {}
```

### 2. 修改同目录的 `SubmissionService.java`

你现在的 `create()` 直接执行 `submissions.insert(row)` 后返回。先增加两个 import。

```java
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.annotation.Transactional;
```

在原有字段后面增加 `events`，并用下面的构造函数替换旧构造函数。保留已有的 `submissions` 和 `problems` 字段。

```java
private final ApplicationEventPublisher events;

public SubmissionService(SubmissionMapper submissions, ProblemService problems,
                         ApplicationEventPublisher events) {
    this.submissions = submissions;
    this.problems = problems;
    this.events = events;
}
```

用下面的方法替换原来的 `create()`，保留类里其余查询方法。

```java
@Transactional
public SubmissionCreatedVO create(long userId, long problemId, CreateSubmissionRequest request) {
    problems.requirePublished(problemId);

    Submission row = new Submission();
    row.setProblemId(problemId);
    row.setUserId(userId);
    row.setLanguage(request.language());
    row.setSourceCode(request.sourceCode());
    row.setStatus(PENDING);
    submissions.insert(row);

    // INSERT 完成后已有自增 ID。注册事务提交后的回调，回滚时不发通知。
    events.publishEvent(new SubmissionQueued(row.getId()));
    return new SubmissionCreatedVO(row.getId().toString(), row.getStatus());
}
```

为什么不直接在 INSERT 下一行调用 RabbitMQ？如果数据库事务尚未提交，Judge 就收到了消息，它通过另一条数据库连接去领取时可能看不到这条记录。把通知安排到事务提交后，能够避免这个顺序问题。这里的 `@Transactional` 很重要，默认情况下没有活动事务时，下面的事务事件监听器不会执行。[Spring 事务事件机制](https://docs.spring.io/spring-framework/reference/data-access/transaction/event.html)

### 3. 写发送端

新建 `poj-core/src/main/java/com/persimmon/pojbackend/service/JudgeNotificationPublisher.java`。

```java
package com.persimmon.pojbackend.service;

import com.persimmon.pojbackend.config.JudgeQueueConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
public class JudgeNotificationPublisher {
    private static final Logger log = LoggerFactory.getLogger(JudgeNotificationPublisher.class);
    private final RabbitTemplate rabbit;

    public JudgeNotificationPublisher(RabbitTemplate rabbit) {
        this.rabbit = rabbit;
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void notifyJudge(SubmissionQueued event) {
        String id = Long.toString(event.submissionId());
        try {
            rabbit.convertAndSend("", JudgeQueueConfig.QUEUE, id, message -> {
                message.getMessageProperties().setDeliveryMode(MessageDeliveryMode.PERSISTENT);
                return message;
            });
            log.info("Published judge notification for submission {}", id);
        } catch (AmqpException ex) {
            // 数据库已经提交，保留 PENDING，由 Judge 补领。
            log.warn("Judge notification failed for submission {} ({})",
                    id, ex.getClass().getSimpleName());
        }
    }
}
```

`AFTER_COMMIT` 决定何时允许发送，`@Async` 配合前面的 `@EnableAsync` 把实际发送交给后台线程。这样 Broker 暂时不可用时，登录用户的提交请求可以及时返回，也能减少 Gateway 等待超过 3 秒的风险。多个后台发送任务的完成顺序可能变化，因此本轮不承诺严格按提交 ID 的顺序评测。

持久化队列保护队列定义，`PERSISTENT` 表达消息需要持久化。发送方法正常返回的日志只能证明本次客户端调用已经返回。这里尚未启用发布者确认（publisher confirms）和不可路由消息回调，因此不能凭日志断言 Broker 已经可靠保存了消息。更不能由此推断 Judge 已经处理完了。[RabbitMQ 发布者确认与消费者确认](https://www.rabbitmq.com/docs/confirms)

## 五、Core 增加按 ID 领取，同时兼容原来的补领

收到消息 42 时，如果仍调用原来的无参领取接口，可能拿到排在前面的 41。我们给原来的接口加一个可选查询参数。这样可以把消息和它对应的提交一一核对，也可以对重复消息直接返回 204。

| 请求 | 用途 |
| --- | --- |
| `POST /internal/judge/tasks/claim?submissionId=42` | 消息触发，只领取 42 |
| `POST /internal/judge/tasks/claim` | 定时补偿，挑选最早可领取的 PENDING |
| `PUT /internal/judge/tasks/42/result` | 沿用已有的带领取凭证的结果回报 |

### 1. 修改 Core 的 `controller/InternalJudgeTaskController.java`

新增 import。

```java
import org.springframework.web.bind.annotation.RequestParam;
```

用下面的代码替换原来的 `claim()`。现有的 `@Positive`、`CacheControl` 等 import 可以复用。

```java
@PostMapping("/claim")
public ResponseEntity<JudgeTaskVO> claim(
        @RequestParam(name = "submissionId", required = false) @Positive Long submissionId) {
    // 每轮补领检查一次过期任务，避免每条 MQ 通知都执行全局过期检查。
    if (submissionId == null) {
        tasks.recoverExpired();
    }

    JudgeTaskVO task = tasks.claim(submissionId);
    if (task == null) {
        return ResponseEntity.noContent().build();
    }
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(task);
}
```

查询参数使用包装类型 `Long`，才能用 `null` 表示没有指定 ID。请求方法和路径没有变，现有的 `InternalJudgeSecurityConfig` 仍然要求服务令牌。Gateway 的路由也无需增加内部接口。

### 2. 修改 Core 的 `service/InternalJudgeTaskService.java`

找到下面两行。

```java
public JudgeTaskVO claim() {
    Long id = submissions.nextPendingIdForUpdate();
```

只把这两行换成下面三行，方法上方原有的 `@Transactional(isolation = Isolation.READ_COMMITTED)` 和从 `if (id == null)` 开始的其余方法体都要保留。

```java
public JudgeTaskVO claim(Long submissionId) {
    // 有 ID 时直接尝试条件更新，无 ID 时复用原有的行锁选取逻辑。
    Long id = submissionId != null ? submissionId : submissions.nextPendingIdForUpdate();
```

这里可以直接复用 `SubmissionMapper.claimForWorker()`。它的 SQL 已经有以下条件。

```sql
WHERE id = #{id} AND status = 'PENDING'
```

假设消息和补偿线程同时想领取 42。数据库对这一行的更新会串行化，先提交成功的一方把状态写成 RUNNING。另一方的条件更新影响 0 行，原有代码会返回空任务，Controller 给出 204。若 42 早已判完，同样返回 204。**指定 ID 领取失败时就结束，不能顺便取另一份任务。** 无参补领仍然走旧的 `FOR UPDATE SKIP LOCKED`，锁和状态更新在同一个短事务内完成。Docker 工作在事务结束之后进行。

这次无需执行新 SQL。上面的 `#{id}` 是 MyBatis 参数占位符，供阅读现有语句使用。

## 六、Judge 监听通知，复用现有判题器

### 1. 修改 `client/InternalJudgeClient.java`

在 `poj-judge/src/main/java/com/persimmon/pojjudge/client/InternalJudgeClient.java` 里，找到原来的 `public JudgeTask claim()`。将方法开头到 `.uri(TASKS + "/claim")` 为止的部分替换成以下代码，下一行接回原来的 `.accept(MediaType.APPLICATION_JSON)`。

```java
public JudgeTask claim(Long submissionId) {
    String path = TASKS + "/claim";
    if (submissionId != null) {
        // 参数来自已经解析过的正整数，不拼接原始消息文本。
        path += "?submissionId=" + submissionId;
    }
    ResponseEntity<JudgeTask> response = http.post()
            .uri(path)
```

既有的 `@LoadBalanced RestClient.Builder`、Bearer 令牌、超时、200/204 判断和 `report()` 全部沿用。换端口时 Judge 仍然通过 Eureka 找到 Core。MQ 解决“什么时候来领”，服务发现解决“去哪个地址领”。

### 2. 修改 `judge/JudgeWorker.java`

在 Judge 的 `JudgeWorker.java` 里增加以下 import。

```java
import com.persimmon.pojjudge.config.JudgeQueueConfig;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import java.nio.charset.StandardCharsets;
```

保留类的字段、构造函数、`evaluate()` 和 `reportWithRetry()`。将原来的 `@Scheduled(fixedDelay = 1000)` 和**整个 `poll()` 方法**一起替换为下方三个方法。原来的 `PojJudgeApplication` 已经含有 `@EnableScheduling`，继续用它启动补偿定时器。

```java
@RabbitListener(queues = JudgeQueueConfig.QUEUE)
public void onSubmission(Message message) throws InterruptedException {
    // 直接按 UTF-8 读文本，管理页面手动投递的测试消息也能处理。
    String body = new String(message.getBody(), StandardCharsets.UTF_8).strip();
    long id;
    try {
        id = Long.parseLong(body);
    } catch (NumberFormatException ex) {
        log.warn("Discarded judge notification with invalid submission ID");
        return;
    }
    if (id <= 0) {
        log.warn("Discarded judge notification with non-positive submission ID");
        return;
    }

    log.info("Received RabbitMQ notification for submission {}", id);
    processOne(id);
}

@Scheduled(initialDelay = 30000, fixedDelay = 30000)
public void recoverPending() throws InterruptedException {
    // 兼容旧提交、发送失败、消费故障及服务刚启动时错过的通知。
    processOne(null);
}

private synchronized void processOne(Long requestedId) throws InterruptedException {
    try {
        if (!ready) {
            if (!fake) {
                judge.removeOrphanContainers();
            }
            ready = true;
        }

        JudgeTask task;
        try {
            task = core.claim(requestedId);
        } catch (IllegalStateException ex) {
            log.warn("Claim unavailable for {} ({})", requestedId, ex.getClass().getSimpleName());
            return;
        }
        if (task == null) {
            if (requestedId != null) {
                log.info("Submission {} is no longer claimable", requestedId);
            }
            return;
        }

        String source = requestedId == null ? "recovery" : "rabbit";
        log.info("Claimed submission {} via {}", task.submissionId(), source);
        JudgeVerdict verdict = evaluate(task);
        reportWithRetry(task.submissionId(), new JudgeResultRequest(task.claimToken(), verdict));
    } catch (InterruptedException ex) {
        Thread.currentThread().interrupt();
        throw ex;
    } catch (IOException ex) {
        log.warn("Could not initialize Docker runner ({})", ex.getClass().getSimpleName());
    } catch (RestClientResponseException ex) {
        log.warn("Claim failed for {} (HTTP {})", requestedId, ex.getStatusCode().value());
    } catch (RestClientException ex) {
        log.warn("Claim failed for {} ({})", requestedId, ex.getClass().getSimpleName());
    }
}
```

### 3. 为什么既有单消费者又有 synchronized？

只配置一个 RabbitMQ 消费线程，仍有另一个线程会执行定时任务。如果两个入口都直接运行 Docker，可能在相同时间执行两份提交，还可能同时修改 `ready`。两个入口都调用同一个 Spring 单例上的 `synchronized processOne()`，因此本机这个 Judge 一次只处理一份提交。若定时器先抢到任务，稍后到达的通知会拿到 204。

Java 的锁只在这个进程内有效。真正跨进程的领取互斥依靠 Core 的 SQL 条件更新。保持本机一个 Judge，现有 `DockerRunner.removeOrphans()` 会按公共标签清理本机容器，多个进程共用同一 Docker 引擎还需要先隔离清理范围。

### 4. 把异常处理和 ACK 对起来

观察上面的代码，你会发现部分错误被记录后直接返回。由于使用 AUTO，这些正常返回也会确认消息。本轮把消息定义为“尝试领取这份提交的通知”，所以通知被确认后，能否恢复要看数据库里的状态。

| 场景 | 这次通知会怎样 | 提交接下来会怎样 |
| --- | --- | --- |
| 收到非法 ID | 记录警告，正常返回并 ACK | 没有可操作的合法 ID |
| 重复投递已完成的 42 | Core 返回 204，监听正常返回并 ACK | 终态保持原值，Docker 不会再执行 |
| Docker 初始化失败，或暂时找不到 Core | 捕获后返回并 ACK | 仍为 PENDING 的提交等待补领 |
| 已经领到任务，结果回报成功 | 监听返回后 ACK | 数据库已经写入终态 |
| 领取响应丢失，或者回报重试耗尽 | 方法可能正常返回并 ACK | 已写入的终态有效，遗留 RUNNING 走原有过期处理 |
| 进程突然退出，Broker 尚未收到 ACK | 连接关闭后，未确认消息可能重新入队 | 再次投递仍要通过条件领取，已有 RUNNING 记录不能再次领取 |

要特别留意 RUNNING 的恢复边界。现有 SQL 在超过 20 分钟后，由下一次无参领取触发 `recoverExpired()`，将遗留任务写成 SYSTEM_ERROR。重新投递消息本身无法拿回丢失的 `claimToken`，也不会自动重判。若所有 Judge 都停了，过期检查要等有 Judge 恢复运行。现有回报失败的有限重试继续使用同一个 ID、凭证和终态。

## 七、编译与启动顺序

先编译两个改动过的模块。第一次会下载 RabbitMQ 依赖。

```powershell
mvn -pl "poj-core,poj-judge" compile
```

启动 MySQL、Docker Desktop 和 RabbitMQ。然后依次启动 Eureka、Core、Gateway，每条命令各用一个终端。先让 Judge 保持停止状态。

```powershell
# 终端 1
mvn -pl poj-eureka spring-boot:run

# 终端 2
mvn -pl poj-core spring-boot:run

# 终端 3
mvn -pl poj-gateway spring-boot:run
```

等 Eureka 出现 Core，前端可以正常登录。保留前几轮的 JWT、服务令牌、Gateway 熔断和 LoadBalancer 配置。前端仍从 `POJfrontend/` 运行 `npm run dev`。

## 八、三个小实验

### 实验一：停着 Judge 提交，再看消息如何被消费

1. 确认所有旧的 Judge 进程都已停止，RabbitMQ 正在运行。打开管理页面的 **Queues and Streams**，记下 `poj.judge.pending` 的初始 Ready 数量。第一次使用时队列可能尚未创建。
2. 通过前端提交一份正确解答，再提交一份能编译但结果错误的代码，记下两个提交 ID。到「我的提交」看 PENDING。稍等管理页面刷新，Ready 应相对增加 2，Consumers 为 0。
3. 新开终端启动 Judge。

```powershell
mvn -pl poj-judge spring-boot:run
```

4. 核对 Judge 日志里的 `Received RabbitMQ notification`、`Claimed submission … via rabbit`、`Reported submission … as AC` 或 `WA`，再核对前端同一 ID 的结果。若启动时 Eureka 还没有同步好，可能先看到领取失败，随后出现 `via recovery`。待服务稳定后再提交一份，确认消息入口也能成功领取。
5. 对照管理页面的几个数字。Ready 是等待投递的数量，Unacked 是已投递但尚未确认的数量。当前只有一个消费者且预取为 1，评测期间可能看到 1 条 Unacked。若评测快于页面刷新，可能直接看到队列清空。队列清空后还要看数据库或前端的终态，才能确认判题结果。

### 实验二：手动重复投递已经 AC 的提交

进入管理页面，打开 `poj.judge.pending` 队列详情，找到 **Publish message**。把前面已经 AC 的提交 ID 作为正文，例如 `42`。只填数字，不加双引号，也不用 JSON 对象。点击发布一次。

Judge 应该打印收到通知，接着打印 `Submission 42 is no longer claimable`。同一 ID 不会再出现新的 `Claimed submission` 和 Docker 评测，原来的 AC 仍在。这里验证的是重复通知的处理。前端再次点击“提交”会创建新的提交 ID，属于另一次业务操作。

### 实验三：RabbitMQ 暂时离线

先让所有提交都完成，正常停止 Judge，保持 Core 和 Gateway 运行。只停止消息队列容器，Docker 引擎仍然运行。

```powershell
docker stop poj-rabbit
```

现在从前端再提交一份解答。Core 应能正常返回提交 ID，列表中留下 PENDING，之后在 Core 日志里看到发送失败。等确认出现发送失败日志，再恢复 RabbitMQ。

```powershell
docker start poj-rabbit
docker exec poj-rabbit rabbitmq-diagnostics -q ping
```

如节点仍在启动，稍后再执行 ping。等 RabbitMQ 恢复后，重新启动 Judge。因为这条通知在发送时失败，队列里可能完全没有它。等待首次 30 秒补偿调度，观察 `Claimed submission … via recovery` 和最终结果。如果还有更早的 PENDING，补偿会先处理它们。

这正是为什么我们在第一阶段保留低频补领。正常路径由消息触发，故障时仍能从数据库找到遗漏的工作。下一步做发布确认和 Outbox 时，可以把实验三拿来对照，观察通知如何由发送端重新发布。

## 九、常见问题

| 现象 | 先检查什么 |
| --- | --- |
| 找不到 RabbitTemplate 或 RabbitListener | 确认 Core 和 Judge 都添加了 Boot 4.2 的 `spring-boot-starter-rabbitmq`，刷新 Maven |
| 启动提示找不到 RABBITMQ_DEFAULT_PASS | 检查文件是否放在 `POJbackend/rabbit-local.properties`，两个模块的工作目录是否分别是模块目录 |
| 管理页面能打开，应用连接失败 | 管理页面是 15672，AMQP 连接是 5672。再核对用户名、虚拟主机和首次初始化的密码 |
| 提交已入库，只有 recovery 日志 | 检查 `create()` 是否通过 Spring Bean 调用且有事务，Core 是否有发送异常，两侧队列名是否一致 |
| 队列里一直有 Ready，消费者为 0 | 确认 Judge 已启动，监听类带有 `@Component`，`@RabbitListener` 所在包在启动类扫描范围内 |
| 出现 PRECONDITION_FAILED | 同名队列的持久化等参数与已有声明不一致。先检查管理页面和两侧配置，保留已有待处理消息 |
| 收到通知后出现 HTTP 401 | 检查 `judge-local.properties` 和服务令牌。RabbitMQ 登录成功与 HTTP 服务鉴权是两次独立校验 |
| Judge 仍然每秒发 claim | 检查旧的 `poll()` 和 `@Scheduled(fixedDelay = 1000)` 是否已经被替换，确认没有上一轮的旧进程 |

最后试着用自己的话解释三件事。为什么用户能在 Judge 离线时拿到提交 ID？为什么同一条消息可以送达两次，Docker 却只运行一次？为什么只靠持久化队列还无法消除数据库提交与消息发送之间的时间差？这三点就是下一轮学习可靠消息投递的起点。
