# RabbitMQ 第二、三阶段：事务发件箱、发布确认与消费重试

上一轮，用户提交后，Core 先把提交写进 MySQL，再通过 `@TransactionalEventListener` 和 `@Async` 发一条消息。现在假设提交 42 刚刚写入，Core 进程就退出了。用户刷新「我的提交」能看到 42，RabbitMQ 却不知道这份任务存在。旧版 Judge 每隔 30 秒可以补领，但 Core 自己并没有保存“我还欠一条通知”这个事实。

本轮分两次运行。**先做第二阶段，用现有 Judge 验证 Core 重启后能自动补发。再做第三阶段，让 Judge 自己决定何时 ACK、何时延迟重试、何时把消息送进死信队列。** 两阶段都沿用第一阶段的消息格式，正文依然是一个十进制提交 ID，例如 `42`。

路径均从 `POJbackend/` 算起。示例沿用 Java 21、Spring Boot 4.2.0、MySQL 8 和本机的 `poj-rabbit` 容器。两个模块已安装 `spring-boot-starter-rabbitmq`，继续使用它。先用一个 Core 和一个 Judge 验证。若上一轮有任务在执行，等它完成后再停进程。

## 一、用同一份提交分清四种确认

```mermaid
sequenceDiagram
    participant U as 用户经网关
    participant C as Core
    participant M as MySQL
    participant R as RabbitMQ
    participant J as Judge
    U->>C: 提交代码
    C->>M: 同一事务写 submission 和 judge_outbox
    M-->>C: 两行一起提交
    C-->>U: HTTP 201，提交 ID 42
    C->>M: 后台任务取得 42 的发送租约
    C->>R: 发布正文 42，要求无法路由时退回
    R-->>C: Publisher Confirm
    C->>M: 收到 ACK 且没有 Return，标记 SENT
    R->>J: 投递 42
    J->>C: 按 ID 领取
    C-->>J: 200，任务与 claimToken
    J->>J: Docker 评测
    J->>C: 用原 claimToken 回报终态
    C-->>J: HTTP 204
    J->>R: Consumer ACK
```

上图画了一种可能的成功顺序。Broker 可以在生产者收到确认之前就向 Judge 投递，甚至 Judge 开始领取时，Outbox 仍显示 SENDING。

| 看到的信号 | 能确定什么 | 还需要观察什么 |
| --- | --- | --- |
| HTTP 201 | 提交与发件箱记录已经一起写入数据库 | 通知是否送达 |
| Publisher Confirm 为 ACK | Broker 确认了本次发布 | 是否因无匹配队列被 Return |
| 回报 HTTP 204 | Core 接受结果或确认同一结果已写入 | 消费端是否成功确认这次投递 |
| Consumer ACK | Broker 可以移除这次投递 | 具体业务结果要看 submission；也可能只是已安排重试或确认重复通知 |

**发布确认和消费者确认相互独立。** 默认交换机收到一条发给不存在队列的消息，也可能给生产者 ACK。开启 mandatory 和 Returns 后，Broker 会先退回无法路由的消息，再发送确认。Spring AMQP 在这种情况下会先填好 `CorrelationData.getReturned()`，再完成确认 Future。因此下面的发布代码会同时判断两个结果。[RabbitMQ 确认机制](https://www.rabbitmq.com/docs/confirms) · [Spring AMQP 发布确认和退回](https://docs.spring.io/spring-amqp/reference/amqp/template.html)

---

# 第二阶段 · 让 Core 有能力恢复未完成的发布

## 二、先建事务发件箱

在 `sql/v6_judge_outbox.sql` 新建以下脚本，选中开发数据库 `poj` 后执行。建表可以在旧应用还保留时完成。切换版本前停止旧 Core，避免它继续按旧方式发布。

```sql
USE poj;

CREATE TABLE IF NOT EXISTS judge_outbox (
    submission_id BIGINT NOT NULL,
    state VARCHAR(12) NOT NULL DEFAULT 'PENDING',
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    lease_token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    last_error VARCHAR(120) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    sent_at DATETIME(3) NULL,
    PRIMARY KEY (submission_id),
    KEY idx_judge_outbox_due (state, next_attempt_at, submission_id),
    CONSTRAINT fk_judge_outbox_submission
        FOREIGN KEY (submission_id) REFERENCES submission(id)
) ENGINE=InnoDB;

-- 一次性补齐旧版尚未判题的提交。已有记录保持原状态，可重复执行。
INSERT INTO judge_outbox (submission_id)
SELECT s.id
FROM submission s
LEFT JOIN judge_outbox o ON o.submission_id = s.id
WHERE s.status = 'PENDING' AND o.submission_id IS NULL
ON DUPLICATE KEY UPDATE attempts = judge_outbox.attempts;
```

这里每份提交只需要一条“可以领取了”的事件，直接用 `submission_id` 做主键。将来增加重判版本、积分结算等多种事件时，再引入独立事件 ID。旧队列里即使还有相同 ID 的通知，Core 的条件领取也会处理重复。

| Outbox 状态 | 时间字段的含义 | 程序下一步 |
| --- | --- | --- |
| PENDING | 最早允许发送的时间 | 到点后尝试取得发送权 |
| SENDING | 本次发送租约的截止时间 | 当前发送者等待确认。租约过期可被其他进程接管 |
| SENT | 已确认成功，具体时刻记在 sent_at | 退出扫描，保留记录便于实验观察 |

`submission.status` 和 `judge_outbox.state` 是两套独立状态。前者描述评测进度，后者描述通知发布进度。Judge 离线时很容易同时看到 `PENDING + SENT`。旧的补领入口先处理了提交时，也可能看到 `AC + PENDING`。

## 三、在 Core 同一事务内写两张表

以下 Core Java 文件都在 `poj-core/src/main/java/com/persimmon/pojbackend/` 下。

### 1. 新建 `mapper/JudgeOutboxMapper.java`

```java
package com.persimmon.pojbackend.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface JudgeOutboxMapper {
    @Insert("INSERT INTO judge_outbox (submission_id) VALUES (#{id})")
    int enqueue(@Param("id") long id);

    // 读一个候选 ID。两个 Core 同时读到相同 ID 是允许的。
    @Select("""
            SELECT submission_id FROM judge_outbox
            WHERE state IN ('PENDING', 'SENDING')
              AND next_attempt_at <= CURRENT_TIMESTAMP(3)
            ORDER BY next_attempt_at, submission_id
            LIMIT 1
            """)
    Long nextDueId();

    // 再次检查到期条件。成功更新一行的发送者才拥有本轮租约。
    @Update("""
            UPDATE judge_outbox
            SET state = 'SENDING', attempts = attempts + 1,
                lease_token = #{token},
                next_attempt_at = TIMESTAMPADD(SECOND, 30, CURRENT_TIMESTAMP(3))
            WHERE submission_id = #{id}
              AND state IN ('PENDING', 'SENDING')
              AND next_attempt_at <= CURRENT_TIMESTAMP(3)
            """)
    int acquire(@Param("id") long id, @Param("token") String token);

    @Update("""
            UPDATE judge_outbox
            SET state = 'SENT', sent_at = CURRENT_TIMESTAMP(3),
                lease_token = NULL, last_error = NULL
            WHERE submission_id = #{id} AND state = 'SENDING' AND lease_token = #{token}
            """)
    int markSent(@Param("id") long id, @Param("token") String token);

    // 第 1、2、3 次失败分别等 2、4、8 秒，最高 60 秒。时间统一由 MySQL 计算。
    @Update("""
            UPDATE judge_outbox
            SET state = 'PENDING', lease_token = NULL, last_error = #{reason},
                next_attempt_at = TIMESTAMPADD(SECOND,
                    CAST(LEAST(60, POW(2, LEAST(attempts, 6))) AS SIGNED),
                    CURRENT_TIMESTAMP(3))
            WHERE submission_id = #{id} AND state = 'SENDING' AND lease_token = #{token}
            """)
    int retryLater(@Param("id") long id, @Param("token") String token,
                   @Param("reason") String reason);
}
```

这里有两次竞争。第一，Core A 和 B 可能同时读到 42。A 更新后把到期时间推到 30 秒后，B 再执行条件更新时影响 0 行。第二，A 卡住，30 秒后 B 接管，写入了自己的新租约。即使 A 这时才收到 ACK，用旧 token 更新也会影响 0 行，避免覆盖 B 的处理结果。

30 秒是租约，无法绝对禁止两个发送动作重叠。进程长时间暂停、网络阻塞、ACK 丢失等都可能产生重复发布。下游仍需幂等。发件箱的 `lease_token` 只用于保护发布记录，Judge 领取得到的 `claimToken` 则保护判题结果，两者用途不同。

### 2. 修改 `service/SubmissionService.java`

删除 `ApplicationEventPublisher` 的 import，新增下面这一行。

```java
import com.persimmon.pojbackend.mapper.JudgeOutboxMapper;
```

保留原有 `PENDING`、`submissions`、`problems` 字段。用下面的代码替换旧的 `events` 字段、构造函数和 `create()`。后面的查询方法继续保留。

```java
private final JudgeOutboxMapper outbox;

public SubmissionService(SubmissionMapper submissions, ProblemService problems,
                         JudgeOutboxMapper outbox) {
    this.submissions = submissions;
    this.problems = problems;
    this.outbox = outbox;
}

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

    // 使用同一数据源和同一个 Spring 事务，第二次 INSERT 失败也必须回滚提交。
    if (outbox.enqueue(row.getId()) != 1) {
        throw new IllegalStateException("Could not enqueue judge notification");
    }
    return new SubmissionCreatedVO(row.getId().toString(), row.getStatus());
}
```

删除旧的 `service/SubmissionQueued.java`。下面还会完整替换 `JudgeNotificationPublisher.java`。这两步要一起完成，否则旧监听器仍引用已经移除的事件类型。

以前数据库事务只能保护提交记录。现在两个 INSERT 都由同一个 Core、同一个 MySQL 数据源执行，第二个 INSERT 失败会让整个事务回滚。事务一旦成功提交，即使 Spring 进程下一瞬间退出，数据库里也保存了需要恢复的通知。

## 四、配置 Confirm、Return 和定时发布

### 1. 修改两个模块的 application.yml

Core 和 Judge 都会发布消息。Core 发布新任务，Judge 在消费故障时发布延迟重试消息。先在这两个文件的 **已有** `spring.rabbitmq` 下面增加相同的三项。

- `poj-core/src/main/resources/application.yml`
- `poj-judge/src/main/resources/application.yml`

```yaml
    publisher-confirm-type: correlated
    publisher-returns: true
    template:
      mandatory: true
```

这里的四个前导空格与现有 `host`、`port`、`connection-timeout` 对齐。保留原有登录配置。第二阶段先让 Judge 使用第一阶段的 AUTO 消费代码，第三阶段再切到 MANUAL。

### 2. 新建一个小型发布工具，两个模块各放一份

文件路径分别为 Core 的 `service/ConfirmedJudgeSender.java` 和 Judge 的 `poj-judge/src/main/java/com/persimmon/pojjudge/judge/ConfirmedJudgeSender.java`。下面是 Core 版本。复制到 Judge 时把第一行改成 `package com.persimmon.pojjudge.judge;`。两个应用可以独立编译，本轮暂时只重复这一小段发布协议代码。

```java
package com.persimmon.pojbackend.service;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

@Component
public class ConfirmedJudgeSender {
    private final RabbitTemplate rabbit;

    public ConfirmedJudgeSender(RabbitTemplate rabbit) {
        this.rabbit = rabbit;
    }

    public void send(String queue, long id, int retryCount) throws InterruptedException {
        // 每次发布单独创建关联对象。同一提交的不同发送尝试有独立的确认结果。
        CorrelationData correlation = new CorrelationData();
        rabbit.convertAndSend("", queue, Long.toString(id), message -> {
            var properties = message.getMessageProperties();
            properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
            properties.setMessageId("judge-" + id);
            properties.setHeader("poj-retry", retryCount);
            return message;
        }, correlation);

        try {
            var confirm = correlation.getFuture().get(5, TimeUnit.SECONDS);
            if (correlation.getReturned() != null) {
                throw new IllegalStateException("UNROUTABLE");
            }
            if (!confirm.ack()) {
                throw new IllegalStateException("BROKER_NACK");
            }
        } catch (TimeoutException ex) {
            throw new IllegalStateException("CONFIRM_TIMEOUT", ex);
        } catch (ExecutionException ex) {
            throw new IllegalStateException("CONFIRM_FAILED", ex);
        }
    }
}
```

`messageId` 用于追踪同一个业务事件，RabbitMQ 不会按这个字段自动去重。`CorrelationData` 用于匹配本次网络发送与 Broker 的回复。第一次发布和第三次补发可以有相同的业务 ID，却必须各自有独立的确认对象。5 秒只限制等待 Future 的时间，建立连接和实际调用发送方法也会消耗时间。

### 3. 在 Core 开启调度

在 Core 的 `config/JudgeQueueConfig.java` 中，把 `EnableAsync` 的 import 和注解分别替换为下面两项，保留原来的队列名、队列 Bean 和 `@Configuration`。

```java
import org.springframework.scheduling.annotation.EnableScheduling;
```

```java
@EnableScheduling
```

当前项目中原来的 `@Async` 只用于已被替换的通知发送器。如果另外写了依赖异步执行的功能，可以同时保留那项注解。

### 4. 完整替换 Core 的 `service/JudgeNotificationPublisher.java`

```java
package com.persimmon.pojbackend.service;

import com.persimmon.pojbackend.config.JudgeQueueConfig;
import com.persimmon.pojbackend.mapper.JudgeOutboxMapper;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class JudgeNotificationPublisher {
    private static final Logger log = LoggerFactory.getLogger(JudgeNotificationPublisher.class);
    private final JudgeOutboxMapper outbox;
    private final ConfirmedJudgeSender sender;
    private final String targetQueue;

    public JudgeNotificationPublisher(JudgeOutboxMapper outbox, ConfirmedJudgeSender sender,
            @Value("${poj.outbox.target-queue:" + JudgeQueueConfig.QUEUE + "}") String targetQueue) {
        this.outbox = outbox;
        this.sender = sender;
        this.targetQueue = targetQueue;
    }

    // 一轮最多处理 10 条。不要在这个方法上加覆盖网络等待的大事务。
    @Scheduled(fixedDelay = 1000)
    public void publishDue() {
        for (int i = 0; i < 10; i++) {
            Long id = outbox.nextDueId();
            if (id == null) {
                return;
            }

            String token = UUID.randomUUID().toString();
            if (outbox.acquire(id, token) != 1) {
                continue;
            }

            try {
                sender.send(targetQueue, id, 0);
            } catch (InterruptedException ex) {
                // 保留 SENDING，租约到期后由任一 Core 接管。
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException ex) {
                String reason = ex instanceof IllegalStateException && ex.getMessage() != null
                        ? ex.getMessage() : ex.getClass().getSimpleName();
                reason = reason.substring(0, Math.min(reason.length(), 120));
                int changed = outbox.retryLater(id, token, reason);
                log.warn("Outbox {} failed: {}, retry rows={}", id, reason, changed);
                return;
            }

            // 若确认后数据库更新失败，保留租约超时恢复机制。
            if (outbox.markSent(id, token) == 1) {
                log.info("Outbox {} confirmed and routed", id);
            } else {
                log.warn("Outbox {} lease changed before completion", id);
            }
        }
    }
}
```

这段代码每次只取得一条记录的租约，再等待这条消息的确认。每个 Mapper 调用独立完成，等待 RabbitMQ 的过程中没有长时间持有数据库行锁。一次失败后结束本轮，下一轮可处理其他已到期的记录。发送失败会按 2、4、8、16、32、60 秒退避，之后保持最多每 60 秒重试一次这条记录。调度周期和其他积压会让实际间隔变长。第一版先持续重试并记录错误，永久配置错误需要修正后才能恢复。

这里仍然有定时查询。原来 Judge 通过 HTTP 高频查询业务队列，现在 Core 本地扫描有索引的发件箱，获取可恢复的发布工作。每个 Core 都会扫描，增加实例并不会消除空闲查询。这是用少量数据库访问换取崩溃恢复能力的教学方案。

## 五、第二阶段先做两个实验

先启动 MySQL、Docker Desktop、Eureka、Gateway，暂时停止 Judge，避免 30 秒补领影响观察。查看本机容器时用 `docker ps -a --filter name=poj-rabbit`。在后端目录编译，再启动 Core。各长时间运行的命令使用独立终端。

```powershell
mvn -pl poj-core compile
mvn -pl poj-core spring-boot:run
```

在数据库控制台保存这条只读查询，实验都用它观察。用实际的提交 ID 对照。

```sql
SELECT s.id, s.status AS judge_status, o.state AS publish_state,
       o.attempts, o.next_attempt_at, o.last_error, o.sent_at
FROM submission s
LEFT JOIN judge_outbox o ON o.submission_id = s.id
ORDER BY s.id DESC
LIMIT 10;
```

### 实验 A：Broker 离线，Core 重启后补发

1. 正常运行时先提交一份测试代码，确认能看到 `PENDING + SENT`，并在 [RabbitMQ 管理页面](http://127.0.0.1:15672/) 的 `poj.judge.pending` 中看到 Ready 增加。
2. 执行 `docker stop poj-rabbit`。保持 MySQL、Core 和 Gateway 运行，再提交一份代码。应仍然拿到提交 ID，Outbox 会在 PENDING 与短暂的 SENDING 之间变化，失败后 `attempts` 增加。
3. 正常停止 Core。执行 `docker start poj-rabbit`，等 `docker exec poj-rabbit rabbitmq-diagnostics -q ping` 成功。再按原命令启动 Core。
4. 等到 `next_attempt_at`，核对刚才那条记录变为 SENT。整个过程中 Judge 都停着，因此这次恢复来自 Core 的发件箱。若停机时恰好是 SENDING，则等租约过期。

### 实验 B：有 Confirm 也可能路由失败

保持 Broker 在线。停掉其他 Core，确保只有这个测试实例能扫描 Outbox。先确认下面的错误队列名在管理页面里不存在，再用临时参数启动 Core。

```powershell
mvn -pl poj-core spring-boot:run "-Dspring-boot.run.arguments=--poj.outbox.target-queue=poj.judge.missing.lab"
```

通过前端提交一份代码。程序仍然声明正确的主队列，只有本次发布的路由键被改错。观察 `last_error` 为 `UNROUTABLE`，这条记录不能标成 SENT。停下这个 Core，去掉临时参数恢复启动，等待下一次发送成功。此时可以用第一阶段 Judge 处理积压并验证 AC、WA。开始第三阶段前，先等它完成再停掉 Judge。

### 可选：模拟“已经发出但来不及写 SENT”

选一条本地测试提交，等评测完成，停掉 Judge。用下面的 SQL **仅对这条实验记录** 模拟本应在成功回写前发生的进程中断。把示例中的 42 换成你的 ID。它会人为制造一条重复通知，保留提交原来的判题结果。

```sql
UPDATE judge_outbox
SET state = 'SENDING', lease_token = UUID(), sent_at = NULL,
    next_attempt_at = TIMESTAMPADD(SECOND, 10, CURRENT_TIMESTAMP(3))
WHERE submission_id = 42 AND state = 'SENT';
```

观察租约到期后 `attempts` 增加、记录重新变成 SENT。启动 Judge 后，这条 ID 已是终态，Core 的条件更新影响 0 行，返回 204。一次发布可能重复，一次判题结果受到数据库状态与凭证保护。这就是我们在业务层处理重复的原因。

---

# 第三阶段 · 让 Judge 能区分重试、拒绝和确认

## 六、画出消息要走的三条路

第一阶段的 `processOne()` 捕获领取异常后直接返回，AUTO 模式会确认这次投递。第三阶段把处理结果明确分成三个分支。

```mermaid
flowchart TD
    Q[主队列 poj.judge.pending] --> J[Judge 收到 ID]
    J -->|回报成功或已经不可领取| A[手动 ACK]
    J -->|领取阶段临时故障且未耗尽| P[发布一份带重试次数的新消息]
    P -->|确认成功才 ACK 原消息| T[重试队列 poj.judge.retry.10s]
    T -->|TTL 到期后通过默认交换机| Q
    J -->|格式非法、明确拒绝或次数耗尽| R[Reject 且不重新入队]
    P -->|无法确认重试副本| R
    R --> X[死信交换机 poj.judge.dlx]
    X --> D[死信队列 poj.judge.dead]
```

- **ACK** 告诉 Broker 可以移除本次投递。消息格式正确，且 Core 返回领取 204 时，也要 ACK。此时可能已被补领、已经完成、ID 不存在或任务数据已由 Core 收尾。
- **延迟重试** 适用于尚未拿到任务时的网络错误、无可用实例、HTTP 5xx 等。将新副本发往一个等待队列，10 秒到期后由 Broker 转回主队列。第一次失败发出 `poj-retry=1`，最多重试 3 次，共最多 4 次正常领取尝试。进程崩溃、重复发布等仍可能产生额外投递。
- **死信** 用于非法格式、不可恢复错误、重试耗尽等需要排查的通知。死信交换机 DLX 负责路由，死信队列 DLQ 保存消息。死信队列没有自动消费者，方便检查。

为什么不直接 `basicNack(tag, false, true)`？最后一个参数为 true 时，消息可能很快又交给同一个消费者。Core 离线十秒钟，Judge 就可能在这十秒内持续失败、重新入队。这里用单独的等待队列限制重试节奏。

## 七、给原有队列增加死信路由

旧主队列 `poj.judge.pending` 已经存在。直接在新的声明中添加不同的队列参数，可能触发 `PRECONDITION_FAILED`。我们对原队列用 RabbitMQ 管理页面的 **Policy** 添加死信规则，新建的等待队列则在代码中声明 TTL。这样可以保留原队列里的消息。[RabbitMQ 死信交换机与策略](https://www.rabbitmq.com/docs/dlx) · [消息 TTL](https://www.rabbitmq.com/docs/ttl)

### 1. 修改两边的 JudgeQueueConfig

Core 和 Judge 的 `config/JudgeQueueConfig.java` 都增加下面两个 import。已有的 `Queue` 和 `Bean` 继续使用。

```java
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
```

两边都保留原来的 `QUEUE` 常量和 `judgePendingQueue()`，在类内追加完全相同的代码。Core 继续保留第二阶段的 `@EnableScheduling`。

```java
public static final String RETRY = "poj.judge.retry.10s";
public static final String DEAD = "poj.judge.dead";
public static final String DLX = "poj.judge.dlx";

@Bean
Declarables judgeRetryTopology() {
    DirectExchange deadExchange = new DirectExchange(DLX, true, false);
    Queue dead = new Queue(DEAD, true);

    // 等待队列没有消费者。每条消息到期后，经默认交换机回到主队列。
    Queue retry = org.springframework.amqp.core.QueueBuilder.durable(RETRY)
            .ttl(10_000)
            .deadLetterExchange("")
            .deadLetterRoutingKey(QUEUE)
            .build();

    return new Declarables(deadExchange, dead, retry,
            org.springframework.amqp.core.BindingBuilder.bind(dead).to(deadExchange).with("dead"));
}
```

这里有两种死信行为。等待队列里消息因过期而被转回主队列。主队列里的消息被消费者拒绝时，按下一步的策略转去专门的死信交换机。等待队列使用统一 TTL，实际投递时间可能略晚于 10 秒。

### 2. 先在管理页面设置主队列策略

在 [RabbitMQ 管理页面](http://127.0.0.1:15672/) 进入 **Admin → Policies → Add / update a policy**。如果之前已经有匹配同一队列的策略，先检查定义，避免只取最高优先级策略时丢失其他规则。本项目第一阶段使用的是默认虚拟主机。

| 字段 | 填写内容 |
| --- | --- |
| Virtual host | `/` |
| Name | `poj-judge-pending-dlx` |
| Pattern | `^poj[.]judge[.]pending$` |
| Apply to | Queues |
| Priority | `10` |
| Definition 第一项 | 键 `dead-letter-exchange`，值 `poj.judge.dlx`，类型 String |
| Definition 第二项 | 键 `dead-letter-routing-key`，值 `dead`，类型 String |

保存后，到主队列详情核对生效的 Policy。Pattern 精确匹配主队列，避免把等待队列和死信队列一起套进规则。后面先启动改好的 Core，发布一份正常测试提交建立连接。确认管理页面里三个队列和 `poj.judge.dlx` 都已出现，交换机确实用 `dead` 绑定了死信队列，再做拒绝实验。DLX 配置缺失或目标不存在时，拒绝的消息可能丢失。

### 3. 修改 Judge 的监听模式

在 `poj-judge/src/main/resources/application.yml` 中，保留第四节的发布确认配置，替换原来的 `spring.rabbitmq.listener` 块。以下片段从 rabbitmq 下面开始。

```yaml
    listener:
      type: simple
      simple:
        acknowledge-mode: manual
        concurrency: 1
        max-concurrency: 1
        prefetch: 1
        default-requeue-rejected: false
```

MANUAL 模式下，监听方法要自己确认这次投递。消息的 delivery tag 在当前 Channel 内有效，所以 ACK 和 Reject 使用监听器收到的同一个 Channel。`basicAck(tag, false)` 中的 false 表示仅确认这条。忙的时候看到 Unacked 为 1 是正常的，`prefetch: 1` 让这个消费者先做完手头这一条。

## 八、改造 JudgeWorker

先确认第四节的 `ConfirmedJudgeSender.java` 已经放到 Judge 的 `judge` 包。完整替换 `poj-judge/src/main/java/com/persimmon/pojjudge/judge/JudgeWorker.java`。下面沿用你的 Docker 判题器、服务鉴权、Eureka 和现有 HTTP 客户端。

```java
package com.persimmon.pojjudge.judge;

import com.persimmon.pojjudge.client.InternalJudgeClient;
import com.persimmon.pojjudge.config.JudgeQueueConfig;
import com.persimmon.pojjudge.dto.JudgeResultRequest;
import com.persimmon.pojjudge.dto.JudgeTask;
import com.rabbitmq.client.Channel;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

@Component
public class JudgeWorker {
    private static final Logger log = LoggerFactory.getLogger(JudgeWorker.class);
    private static final int MAX_RETRIES = 3;
    private static final int MAX_REPORT_ATTEMPTS = 3;

    private enum Outcome { ACK, RETRY, DEAD }

    private final InternalJudgeClient core;
    private final DockerJavaJudge judge;
    private final ConfirmedJudgeSender sender;
    private final boolean fake;
    private boolean ready;

    public JudgeWorker(InternalJudgeClient core, DockerJavaJudge judge,
                       ConfirmedJudgeSender sender,
                       @Value("${poj.judge.fake:false}") boolean fake) {
        this.core = core;
        this.judge = judge;
        this.sender = sender;
        this.fake = fake;
        if (fake) {
            log.warn("Fake judge enabled: claimed submissions will be reported as AC");
        }
    }

    @RabbitListener(queues = JudgeQueueConfig.QUEUE)
    public void onSubmission(Message message, Channel channel) throws IOException {
        long tag = message.getMessageProperties().getDeliveryTag();
        Outcome outcome;
        try {
            outcome = handleNotification(message);
        } catch (InterruptedException ex) {
            // 关闭期间若已领取，重投也只能依靠 Core 的状态判断能否再领。
            Thread.currentThread().interrupt();
            channel.basicNack(tag, false, true);
            return;
        } catch (RuntimeException ex) {
            log.warn("Unexpected notification failure ({})", ex.getClass().getSimpleName());
            outcome = Outcome.DEAD;
        }

        // ACK/Reject 放在业务异常捕获范围外，避免 ACK 失败后再次确认同一 tag。
        if (outcome == Outcome.ACK) {
            channel.basicAck(tag, false);
        } else {
            channel.basicReject(tag, false);
        }
    }

    private Outcome handleNotification(Message message) throws InterruptedException {
        long id;
        int retries;
        try {
            id = Long.parseLong(new String(message.getBody(), StandardCharsets.UTF_8).strip());
            Object header = message.getMessageProperties().getHeaders().get("poj-retry");
            // 第一阶段已经存在的通知没有这个头，按首次投递处理。
            retries = header == null ? 0 : Integer.parseInt(header.toString());
        } catch (NumberFormatException ex) {
            log.warn("Invalid judge notification format");
            return Outcome.DEAD;
        }
        if (id <= 0 || retries < 0 || retries > MAX_RETRIES) {
            log.warn("Invalid submission ID or retry count");
            return Outcome.DEAD;
        }

        log.info("Received submission {} retry={}", id, retries);
        Outcome result = processOne(id);
        if (result != Outcome.RETRY) {
            return result;
        }
        if (retries >= MAX_RETRIES) {
            log.warn("Claim retries exhausted for {}", id);
            return Outcome.DEAD;
        }

        try {
            // 等待副本的 Confirm，并检查 Return，然后才允许外层 ACK 原消息。
            sender.send(JudgeQueueConfig.RETRY, id, retries + 1);
            log.info("Scheduled retry {} for submission {}", retries + 1, id);
            return Outcome.ACK;
        } catch (RuntimeException ex) {
            log.warn("Retry publish unconfirmed for {} ({})", id, ex.getClass().getSimpleName());
            return Outcome.DEAD;
        }
    }

    @Scheduled(initialDelay = 30000, fixedDelay = 30000)
    public void recoverPending() throws InterruptedException {
        // 补领来自数据库，没有 RabbitMQ 的 delivery tag。失败时留给下一轮恢复。
        Outcome result = processOne(null);
        if (result != Outcome.ACK) {
            log.warn("Recovery attempt finished with {}", result);
        }
    }

    private synchronized Outcome processOne(Long requestedId) throws InterruptedException {
        JudgeTask task;
        try {
            if (!ready) {
                if (!fake) {
                    judge.removeOrphanContainers();
                }
                ready = true;
            }
            task = core.claim(requestedId);
        } catch (IOException | ResourceAccessException | IllegalStateException ex) {
            log.warn("Claim unavailable for {} ({})", requestedId, ex.getClass().getSimpleName());
            return Outcome.RETRY;
        } catch (RestClientResponseException ex) {
            log.warn("Claim failed for {} (HTTP {})", requestedId, ex.getStatusCode().value());
            return isTransient(ex) ? Outcome.RETRY : Outcome.DEAD;
        } catch (RestClientException ex) {
            log.warn("Invalid claim response for {}", requestedId);
            return Outcome.DEAD;
        }

        if (task == null) {
            if (requestedId != null) {
                log.info("Submission {} is no longer claimable", requestedId);
            }
            return Outcome.ACK;
        }

        String source = requestedId == null ? "recovery" : "rabbit";
        log.info("Claimed submission {} via {}", task.submissionId(), source);
        JudgeVerdict verdict = evaluate(task);
        JudgeResultRequest result = new JudgeResultRequest(task.claimToken(), verdict);
        // 已领取的任务只重试回报。重新投递一个 ID 无法还原本次领取凭证和结果。
        return reportWithRetry(task.submissionId(), result) ? Outcome.ACK : Outcome.DEAD;
    }

    private boolean isTransient(RestClientResponseException ex) {
        int code = ex.getStatusCode().value();
        return code == 408 || code == 429 || ex.getStatusCode().is5xxServerError();
    }

    private JudgeVerdict evaluate(JudgeTask task) throws InterruptedException {
        if (fake) {
            return JudgeVerdict.AC;
        }
        try {
            return judge.evaluate(task);
        } catch (IOException | RuntimeException ex) {
            ready = false;
            log.warn("Judging {} failed ({})", task.submissionId(), ex.getClass().getSimpleName());
            return JudgeVerdict.SYSTEM_ERROR;
        }
    }

    private boolean reportWithRetry(String id, JudgeResultRequest result)
            throws InterruptedException {
        for (int attempt = 1; attempt <= MAX_REPORT_ATTEMPTS; attempt++) {
            try {
                core.report(id, result);
                log.info("Reported submission {} as {}", id, result.status());
                return true;
            } catch (IllegalStateException | ResourceAccessException ex) {
                log.warn("Report attempt {} unavailable for {}", attempt, id);
            } catch (RestClientResponseException ex) {
                log.warn("Report attempt {} for {} (HTTP {})",
                        attempt, id, ex.getStatusCode().value());
                if (!isTransient(ex)) {
                    return false;
                }
            } catch (RestClientException ex) {
                log.warn("Invalid report response for {}", id);
                return false;
            }
            if (attempt < MAX_REPORT_ATTEMPTS) {
                Thread.sleep(1000L * attempt);
            }
        }
        log.warn("Result still unconfirmed for submission {}", id);
        return false;
    }
}
```

### 读懂代码的三个分界点

**第一，延迟队列里放的是一份新消息。** 原消息还在主队列的 Unacked 中。只有新副本的 Confirm 和路由都通过，才 ACK 原消息。若重试发布失败并且原消费通道仍可用，就拒绝原消息进入 DLQ。若连接本身断开，尚未确认的投递可能重新入队。若副本已发送但还没来得及 ACK 就崩溃，原消息和副本可能同时出现，仍然需要数据库去重。

**第二，领取超时不确定 Core 有没有提交事务。** 重新按指定 ID 请求时，如果上一轮已把它写成 RUNNING，领取返回 204，Judge 会确认这张通知。它无法获得上次丢失的凭证。现有过期机制会在后续无参补领时收尾超过 20 分钟的 RUNNING。这里的 204 只代表当前没有任务可交给这个调用者。

**第三，已经有判题结果时，优先保住手上的结果。** 回报网络失败时，用同一 ID、claimToken 和 verdict 再发，最多三次。401、403、404、409 这类明确拒绝走排查路径。对 RabbitMQ 入口，最终未确认会将原始通知送入死信队列。通知只有 ID，无法从它恢复内存里的结果。数据库可能已经写成功，也可能仍为 RUNNING。先查数据库再决定怎样处理。定时补领没有原消息可拒绝，因此只记录日志。AC、WA、CE、TLE、SYSTEM_ERROR 都是业务终态，只要 Core 已确认回报，消息就应 ACK。

## 九、联调与故障实验

先编译，然后分别启动改好的 Core 和 Judge。确保 MySQL、Docker、RabbitMQ、Eureka、Gateway 正常。两个模块从各自工作目录读取原有配置，仍能用一条 Maven 命令分别启动。

```powershell
mvn -pl "poj-core,poj-judge" compile

# 终端 A
mvn -pl poj-core spring-boot:run

# 终端 B
mvn -pl poj-judge spring-boot:run
```

### 实验 C：正常消费，再投递重复消息和非法消息

1. 确认主队列详情显示上面创建的策略，DLX 的绑定目标是 `poj.judge.dead`。记录三个队列初始的 Ready 数量。把 Judge 的假判开关保持为 false。
2. 从页面提交一道题，看到 `retry=0`、`via rabbit` 和成功回报。查询数据库，核对终态与 SENT。Docker 执行时可能短暂看到 Unacked 为 1。
3. 在管理页面进入主队列的 **Publish message**，只发刚完成的提交 ID 数字。Judge 应显示不可再次领取，主队列恢复空闲，死信队列也没有因此增加。
4. 再向主队列发一次纯文本 `bad-id`。Judge 记录格式错误，DLQ 的 Ready 数量应增加 1。打开死信队列，用 **Get messages** 查看时选择带 **requeue** 的模式以保留消息。检查 `x-death` 的队列名和拒绝原因。

### 实验 D：观察 10 秒延迟和重试上限

为了稳定复现，先让正常队列清空、Judge 空闲。停掉这一份 Judge，再用下面的命令启动唯一的 Judge，临时把目标服务名改成一个不存在的名称。使用这个方法不用停掉真实 Core，也不会影响浏览器登录。实验期间不要提交真实任务。

```powershell
mvn -pl poj-judge spring-boot:run "-Dspring-boot.run.arguments=--poj.judge.core-base-url=http://poj-core-missing-lab"
```

在主队列的管理页面手动发布一个**已经完成**的提交 ID。由于 Judge 找不到实验服务名，领取请求在访问数据库前就失败。观察终端和队列，典型时间如下。

| 相对时间 | Judge 看到的重试次数 | 之后的动作 |
| --- | --- | --- |
| 约 0 秒 | 0 | 发布 retry=1，原投递 ACK |
| 约 10 秒 | 1 | 发布 retry=2 |
| 约 20 秒 | 2 | 发布 retry=3 |
| 约 30 秒 | 3 | 次数耗尽，拒绝原消息，进入 DLQ |

各行预期有少量时间偏差。等待期间主队列可能是空的，去 `poj.judge.retry.10s` 看 Ready。补偿线程也可能打印一次 `requestedId` 为 null 的领取失败，它没有重试消息，和这条实验 ID 分开看。

最后按 Ctrl+C 停掉实验 Judge，去掉参数按正常命令启动。可以再把这个已完成 ID 投到主队列一次，验证恢复后能得到 204 且不会重新判题。若想看恢复过程中成功消费的效果，可以在第二次等待期间重启正常 Judge，等消息到期回流。

### 实验 E：一条死信该怎么处理

死信队列里的消息表示某次通知有异常，不能据此直接把数据库状态改为 PENDING。先看正文、`poj-retry`、`x-death` 和 Judge 日志，再用第五节的 SQL 查对应提交。

| 当前数据 | 合适的处理 |
| --- | --- |
| 正文非法或 ID 不存在 | 排查消息来源，记录后处理该条异常通知 |
| PENDING | 修复故障后，可向主队列重新发布一次纯数字 ID，不带旧重试头。30 秒补领也可能已经接手 |
| RUNNING | 先查是否仍在评测、回报是否失败。按当前设计等待过期收尾，避免并发重判 |
| 已有 AC、WA 等终态 | 说明评测已有结果，核对日志即可。重复通知不会覆盖终态 |

手动重放是一次新的发布，原死信仍需按排查结果单独处理。观察实验时保留原记录，避免误删其他待排查消息。

## 十、两阶段做完后，系统实际保证了什么？

| 故障位置 | 恢复依据 |
| --- | --- |
| 保存 submission 成功，插入 Outbox 失败 | 同一 MySQL 事务回滚，避免只留下提交 |
| MySQL 提交后 Core 重启 | Outbox 仍有 PENDING，后台重新扫描 |
| Broker 收到消息，Core 丢失确认或写 SENT 失败 | 超时重试或租约过期，可能重复发布 |
| Judge 收到重复 ID | `WHERE id = ? AND status = 'PENDING'` 只允许一次成功领取 |
| Judge 领取前暂时无法访问 Core | 10 秒 TTL 重试，耗尽后进入死信队列，数据库 PENDING 还有低频补领 |
| Judge 领取后退出或丢失结果 | 数据库 RUNNING 仍依靠原有过期收尾。这一阶段没有持久化 Judge 内存里的评测结果 |

最多一次投递（at-most-once）容许丢失而不主动重发。至少一次投递（at-least-once）会在结果不确定时再次尝试，因此业务需要处理重复。我们的 Outbox 在数据库和 Broker 最终恢复、发送任务持续运行且路由配置正确的前提下，采用至少一次的发布策略。它与幂等领取配合，减少了重复执行。整个判题过程仍有可能在领取后中断，不能承诺每份提交都恰好成功评测一次。

最后注意两个边界。第一，默认的死信转发在目标不可用时可能丢失消息，等待队列也依赖这个机制。数据库补领仍然有价值。第二，死信记录和补领可以并存，尤其是短暂故障恢复后，提交可能已经完成而死信仍在。因此判断用户最终看到什么，始终以 `submission` 为准。[RabbitMQ 死信转发安全性](https://www.rabbitmq.com/docs/dlx#safety)

## 十一、排查速查表

| 现象 | 优先核对 |
| --- | --- |
| Core 正常创建提交，却没有 Outbox 行 | 是否仍在运行上一阶段的 Core，所有实例是否连接同一个 `poj` 数据库，`create()` 是否替换了原事件发送 |
| 一直是 PENDING 且 attempts 为 0 | Core 的 `@EnableScheduling`、扫描器包名、数据库时间与 `next_attempt_at` |
| 一直 CONFIRM_TIMEOUT | 两端的 `publisher-confirm-type: correlated` 是否写在 `spring.rabbitmq` 下，查看 Broker 连接状态 |
| 错误队列仍标成 SENT | 核对 `publisher-returns`、`template.mandatory` 和 `getReturned()`，确认其他 Core 没有抢先发往正确队列 |
| PRECONDITION_FAILED | 核对两边主队列声明。原队列的 DLX 用 Policy，避免直接追加不兼容的声明参数 |
| Unacked 长时间为 1 | 先看 Docker 评测是否结束，再看监听方法所有分支是否 ACK、Reject 或 Nack，核对是否使用监听 Channel |
| 等待队列里消息到期却没回主队列 | 检查等待队列参数、默认交换机的空名称、目标主队列名，以及是否有误匹配的策略 |
| 非法消息消失却没进 DLQ | 检查主队列生效的 Policy、交换机名、路由键 `dead` 和绑定，确认旧版 AUTO 消费者已关闭 |

做完后，可以尝试解释这三个问题。Broker 已 ACK 的消息为什么仍可能需要重发？Judge 已 ACK 的投递为什么不一定已经产生 AC 或 WA？一份消息已经进了死信队列，提交为什么仍可能在前端显示 AC？把这三条链路分开看，后面再增加并行消费者时就更容易判断问题出在哪里。
