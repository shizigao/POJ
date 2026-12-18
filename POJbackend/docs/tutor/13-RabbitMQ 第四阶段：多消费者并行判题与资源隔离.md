# RabbitMQ 第四阶段：多消费者并行判题与资源隔离

准备四份不同的提交，先用一个消费者跑一遍，再用两个消费者跑一遍。我们要从日志和数据库里回答三个问题。

1. 两份不同的代码能否同时评测？
2. 两个消费者加上每 30 秒运行的补领任务，最多会同时处理几份提交？
3. 同一份提交的通知重复投递时，Docker 会不会执行两次？

这一阶段先完成**一个 Judge 进程、两个 RabbitMQ 消费者、最多两份并行任务**。最后再把相同的总额度分给两个 Judge 进程，体验同一队列上的竞争消费。所有改动都在 `poj-judge`。沿用第 12 篇的 Outbox、发布确认、延迟重试、死信队列和手动 ACK。Core 已有的条件领取和结果回报直接复用。

以下命令从 `E:\Projects\POJ\POJbackend` 开始，适用于 Windows PowerShell 5.1 和 PowerShell 7。先等已有任务完成，正常停止旧版 Judge。旧版会用公共标签清理容器，实验过程中只运行本篇改好后的 Judge。

## 一、先预测一下，只改 concurrency 会发生什么

打开 `poj-judge/src/main/java/com/persimmon/pojjudge/judge/JudgeWorker.java`。现在消费线程和补领线程最终都会进入这个方法。

```java
private synchronized Outcome processOne(Long requestedId) throws InterruptedException {
```

Spring 默认只创建一份这个 Worker Bean。实例方法上的 `synchronized` 要求线程先取得同一个 Worker 对象的锁，直到领取、编译、运行和回报全部结束才释放。即使 RabbitMQ 已经向两个消费者各投递一条消息，第二个线程也可能拿着未确认的消息一直等在方法入口。

如果直接去掉锁，又会出现两个问题。

- 两个 RabbitMQ 消费线程加上一个定时补领线程，最多有三个线程同时进入判题流程。RabbitMQ 的消费者数管不到定时器。
- 旧版判题发生异常时会设置 `ready = false`。下一份任务会调用 `removeOrphanContainers()`，后者查找所有带 `com.persimmon.poj.judge=local` 标签的容器并强制清理。此时另一份提交可能还在正常运行。

因此我们把控制职责分开。

```mermaid
flowchart TD
    Q[主队列 poj.judge.pending] --> A[消费者 A]
    Q --> B[消费者 B]
    T[30 秒补领线程] --> S
    A --> S{共享的 Semaphore：2 个许可}
    B --> S
    S -->|先拿许可，再领取| C[Core 条件更新 PENDING 到 RUNNING]
    C -->|拿到任务| D[独立工作目录与独立容器]
    D --> R[用本次 claimToken 回报]
    R --> F[finally 归还许可]
    C -->|204 或领取异常| F
```

| 机制 | 管理的范围 | 本轮设置 |
| --- | --- | --- |
| `concurrency` | 一个监听容器中的消费者数 | 固定为 2 |
| `prefetch` | 每个消费者手里尚未确认的投递数量 | 每人 1 条 |
| `Semaphore` | 同一个 JVM 内，消息和补领共享的执行额度 | 2 个许可 |
| Core 的条件更新 | 所有进程对同一提交的领取 | 只有 PENDING 能成功改为 RUNNING |
| Docker 限制 | 单个编译或运行容器 | 继续使用已有 CPU、内存、进程数和只读挂载限制 |

RabbitMQ 会将同一队列的消息分配给可以接收的消费者。一个消费者迟迟没有 ACK 时，预取额度用完，另一个先完成的消费者可以先拿到下一条。所以每人完成的数量未必相等，提交的完成顺序也可能变化。[Spring AMQP 消费并发](https://docs.spring.io/spring-amqp/reference/amqp/listener-concurrency.html) · [RabbitMQ 消费者预取](https://www.rabbitmq.com/docs/consumer-prefetch)

## 二、先确定本机能承担多少并发

在 PowerShell 中查看 Docker Desktop 的 Linux 引擎资源。

```powershell
docker info --format 'CPU={{.NCPU}} MemoryBytes={{.MemTotal}}'
docker stats --no-stream
```

你当前的 `DockerJavaJudge` 对每份提交只编译一次，之后按顺序逐个运行测试用例。编译容器内存上限是 512 MiB，运行容器按 `task.memoryLimitMb()` 设定，当前建题接口最高允许 1024 MiB。`DockerRunner` 给每个容器配置了 `--cpus 1` 和 `--pids-limit 64`。

估算时，先按最吃资源的阶段计算单份任务上限。例如两份内存限制为 256 MiB 的提交同时编译，两个容器的内存上限合计为 1024 MiB。若两份题目运行时都允许 1024 MiB，容器上限合计可达 2048 MiB。此外还要给 RabbitMQ、Docker 引擎和宿主机服务留出空间。容器上限代表允许使用的最大额度，实际占用随程序变化。[Docker 容器资源限制](https://docs.docker.com/engine/containers/resource_constraints/)

本篇选择 2 作为本地实验起点。机器资源紧张时从 1 开始。现有判题器用容器启动到结束的实际经过时间判超时，包含 JVM 启动。并行任务过多会增加竞争，可能使原来刚好通过的用例变成 TLE。实验时同时关注正确率和总耗时。

## 三、统一配置消费者数量和执行额度

打开 `poj-judge/src/main/resources/application.yml`。在原来的 `poj.judge` 下新增 `parallelism` 和 `worker-id`。下面给出完整的 `poj` 块，替换文件末尾已有的同名块。

```yaml
poj:
  judge:
    # 同一进程使用一个配置值控制消费线程数和共享许可数。
    parallelism: ${POJ_JUDGE_PARALLELISM:2}
    # 同一 Docker 引擎上同时运行的进程必须使用不同 ID。
    worker-id: ${POJ_JUDGE_WORKER_ID:local}
    core-base-url: http://poj-core
    service-token: ${POJ_JUDGE_SERVICE_TOKEN}
    fake: ${POJ_JUDGE_FAKE:false}
    work-root: ${POJ_JUDGE_WORK_ROOT:./target/poj-judge-work}
    image: ${POJ_JUDGE_IMAGE:eclipse-temurin:21-jdk-jammy}
```

再找到 `spring.rabbitmq.listener`，只替换 `listener` 这一段。下方缩进接在已有的 `spring.rabbitmq` 下，上一章的 Confirm、Return 和 mandatory 配置仍然需要。

```yaml
    listener:
      type: simple
      simple:
        acknowledge-mode: manual
        concurrency: ${poj.judge.parallelism}
        max-concurrency: ${poj.judge.parallelism}
        prefetch: 1
        default-requeue-rejected: false
```

最小、最大消费者数相同，让这次实验始终使用固定数量。预取为 1 时，一个消费者通常最多拿着一份未确认任务。以后只要用启动参数覆盖 `poj.judge.parallelism`，监听器和信号量会一起变化。

## 四、先把 Docker 清理改成只在启动时执行

下面提到的 Java 文件都在 `poj-judge/src/main/java/com/persimmon/pojjudge/judge/` 目录下。先处理容器生命周期，再改 Worker 的并发入口。

### 1. 给 DockerRunner 的容器标签加上进程身份

打开 `DockerRunner.java`，将原来的常量 `private static final String LABEL = "com.persimmon.poj.judge=local";` 和它的注释替换为以下字段。

```java
/** 只清理属于本 Worker ID 的容器。重启后复用相同 ID，才能找到上次的残留。 */
private final String workerLabel;
```

保留原来的 `private final String image;`，替换旧构造函数和紧邻的构造函数注释。

```java
public DockerRunner(@Value("${poj.judge.image}") String image,
                    @Value("${poj.judge.worker-id}") String workerId) {
    if (!workerId.matches("[a-zA-Z0-9_-]{1,40}")) {
        throw new IllegalArgumentException("Invalid poj.judge.worker-id");
    }
    this.image = image;
    this.workerLabel = "com.persimmon.poj.judge=" + workerId;
}
```

在 `run()` 组装 `docker create` 的参数列表中，把包含 `LABEL` 的那一行替换为下面这一行。

```java
"create", "--name", name, "--label", workerLabel, "--pull", "never",
```

再把原来的 `removeOrphans()` 及其方法注释替换为下面两段方法。原有的 `control()`、`remove()` 和 `run()` 中的 `finally` 清理继续复用。

```java
/** 启动时调用。调用者先取得该 Worker ID 的本机文件锁。 */
public void removeOrphans() throws IOException, InterruptedException {
    String ids = control(List.of("ps", "-aq", "--filter", "label=" + workerLabel), "list");
    for (String id : ids.lines().filter(line -> !line.isBlank()).toList()) {
        remove(id.strip());
    }
}

/** 只读检查 Docker 引擎和本地判题镜像，运行期间可以安全调用。 */
public void checkImage() throws IOException, InterruptedException {
    control(List.of("image", "inspect", "--format", "{{.Id}}", image), "image inspect");
}
```

例如 A 的标签为 `com.persimmon.poj.judge=judge-a`，B 的标签为 `com.persimmon.poj.judge=judge-b`。A 重启时只查 A 的容器。容器名继续使用原来的 UUID，每个正在执行的 `run()` 只在自己的 `finally` 里删除本次创建的容器。

### 2. 在 DockerJavaJudge 中集中处理启动与关闭

同一台电脑上最容易犯的错误是重复启动两次默认配置。两个进程都叫 `local` 时，第二个可能误删第一个的容器。因此在清理之前，先用操作系统文件锁占住 Worker ID。文件锁只负责本机进程身份，RabbitMQ 和 MySQL 的业务去重另有职责。

打开 `DockerJavaJudge.java`，新增以下 import。

```java
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.StandardOpenOption;
```

保留原来的编译脚本、运行脚本、输出限制、`docker` 和 `workRoot` 字段。将旧构造函数、旧 `removeOrphanContainers()` 及这两个方法的注释一起替换为以下内容。后面的 `evaluate()`、`check()`、`normalize()` 保留。

```java
private final String workerId;
private final boolean fake;
private FileChannel lockChannel;
private FileLock workerLock;

public DockerJavaJudge(DockerRunner docker,
                       @Value("${poj.judge.work-root}") String workRoot,
                       @Value("${poj.judge.worker-id}") String workerId,
                       @Value("${poj.judge.fake:false}") boolean fake) {
    this.docker = docker;
    this.workRoot = Path.of(workRoot).toAbsolutePath().normalize();
    this.workerId = workerId;
    this.fake = fake;
}

@PostConstruct
public void initialize() throws IOException, InterruptedException {
    // 放到当前用户的共同目录，两个启动终端即使用不同工作目录也能检查重名。
    Path lockDir = Path.of(System.getProperty("user.home"), ".poj", "judge-locks");
    Files.createDirectories(lockDir);
    Path lockPath = lockDir.resolve(workerId + ".lock");
    lockChannel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
    try {
        workerLock = lockChannel.tryLock();
        if (workerLock == null) {
            throw new IllegalStateException("Worker ID already running: " + workerId);
        }
        if (!fake) {
            docker.removeOrphans();
            docker.checkImage();
        }
    } catch (IOException | InterruptedException | RuntimeException ex) {
        // 初始化失败的 Bean 不一定收到销毁回调，在这里主动关闭通道。
        lockChannel.close();
        throw ex;
    }
}

@PreDestroy
public void close() throws IOException {
    if (lockChannel != null) {
        // 关闭通道会释放文件锁。保留空文件，避免删除和重新创建之间的竞态。
        lockChannel.close();
    }
}

public void checkImage() throws IOException, InterruptedException {
    docker.checkImage();
}
```

`@PostConstruct` 在 Bean 初始化阶段执行。Spring 必须先准备好 `DockerJavaJudge`，才能把它注入 Worker 并启动消费。这样批量清理只会出现在这个 Worker 还没有运行任务的阶段。默认真实判题时，Docker 或镜像不可用会让 Judge 启动失败，修好 Docker 后重新启动即可。运行中遇到故障，下面的 Worker 只会做只读镜像检查。

文件存在不代表锁被占用，是否能启动由 `tryLock()` 决定。操作系统会在进程退出后释放锁。这个保护的适用范围是**本机同一系统用户、同一个用户目录、按本篇方式启动的 Judge**。不同机器、不同系统用户或连接同一个远程 Docker 引擎时，仍要分配互不重复的 Worker ID。默认 `local` 与旧版标签兼容，切换前确认旧版进程已经退出。

### 3. 原来的工作目录为什么可以复用

你已经在 `evaluate()` 中使用了下面的代码。

```java
Path work = Files.createTempDirectory(workRoot, "submission-");
```

即使两个消费者都在 `./target/poj-judge-work` 下面操作，实际写入的是两个不同子目录。每次方法调用的 `source`、`program`、`input` 都是局部变量。某次评测覆盖自己的 `stdin.txt` 时，另一份提交的输入文件不会被改写。编译和运行容器继续分别挂载各自文件，源码和预期输出的可见范围沿用之前的设计。

## 五、用 Semaphore 控制真正的判题并发

打开 `JudgeWorker.java`。这里采用局部替换，沿用你已经实现的手动 ACK、重试发布确认、死信和 HTTP 回报策略。

### 1. 新增 import，替换字段和构造函数

```java
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
```

找到 `private boolean ready;`，删除这一行和原来的构造函数。保留已有的 `core`、`judge`、`sender`、`fake`、日志、枚举和两个重试次数常量。在原来的位置加入下面的内容。

```java
private final Semaphore slots;
private final String workerId;
private final AtomicInteger evaluating = new AtomicInteger();

public JudgeWorker(InternalJudgeClient core, DockerJavaJudge judge,
                   ConfirmedJudgeSender sender,
                   @Value("${poj.judge.fake:false}") boolean fake,
                   @Value("${poj.judge.parallelism}") int parallelism,
                   @Value("${poj.judge.worker-id}") String workerId) {
    if (parallelism < 1) {
        throw new IllegalArgumentException("poj.judge.parallelism must be positive");
    }
    this.core = core;
    this.judge = judge;
    this.sender = sender;
    this.fake = fake;
    this.workerId = workerId;
    // 公平模式让已经等待的补领线程也能在有名额时继续执行。
    this.slots = new Semaphore(parallelism, true);
    log.info("Judge worker={} parallelism={} fake={}", workerId, parallelism, fake);
    if (fake) {
        log.warn("Fake judge enabled: claimed submissions will be reported as AC");
    }
}
```

`slots` 决定能同时进入几个任务。`evaluating` 只统计正在执行评测方法的数量，用来观察实验。多个线程同时加一、减一时，`AtomicInteger` 可以避免普通 `int++` 的读改写竞争。不要用“先判断计数小于 2，再把计数加一”的两步操作替代信号量，两个线程可能同时通过判断。

### 2. 替换整个 processOne 方法

从原来的 `private synchronized Outcome processOne(...)` 开始，直到下一段 `private boolean isTransient(...)` 之前，替换成以下三个方法。

```java
private Outcome processOne(Long requestedId) throws InterruptedException {
    // 在领取之前排队。没有名额时，数据库中的提交仍可以保持 PENDING。
    slots.acquire();
    try {
        return claimAndJudge(requestedId);
    } finally {
        // 204、HTTP 错误、正常完成和中断都经此归还许可。
        slots.release();
    }
}

private Outcome claimAndJudge(Long requestedId) throws InterruptedException {
    JudgeTask task;
    try {
        if (!fake) {
            // Docker 运行中不可用时先走原有的领取前重试，避免先占住 RUNNING。
            judge.checkImage();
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
    JudgeVerdict verdict = evaluateWithLog(task, source);
    JudgeResultRequest result = new JudgeResultRequest(task.claimToken(), verdict);
    return reportWithRetry(task.submissionId(), result) ? Outcome.ACK : Outcome.DEAD;
}

private JudgeVerdict evaluateWithLog(JudgeTask task, String source) throws InterruptedException {
    long started = System.nanoTime();
    int active = evaluating.incrementAndGet();
    try {
        log.info("START worker={} thread={} id={} via={} active={}",
                workerId, Thread.currentThread().getName(), task.submissionId(), source, active);
        return evaluate(task);
    } finally {
        int remaining = evaluating.decrementAndGet();
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;
        log.info("END worker={} id={} elapsedMs={} active={}",
                workerId, task.submissionId(), elapsedMs, remaining);
    }
}
```

再到原来的 `private JudgeVerdict evaluate(JudgeTask task)` 中，删除 catch 块里的 `ready = false;` 这一行，保留其余异常处理、日志和 `SYSTEM_ERROR` 返回值。现在搜索 Judge 源码，旧的 `ready`、`removeOrphanContainers()` 和 `synchronized Outcome processOne` 应该都已消失。

### 3. 为什么先拿许可，再 HTTP 领取

本轮把一次领取、Docker 评测、有限的 HTTP 回报重试都放进同一个许可的生命周期。假设 A、B 正在评测，补领线程也到了触发时间。它会在 `acquire()` 等待，等到 A 或 B 完成回报再调用 Core。否则提交可能提前变成 RUNNING，在 JVM 内排队的时间还会算进现有 20 分钟过期窗口。

`acquire()` 写在 `try` 之前有个细节。等待许可时线程可能被中断。如果没有成功取得许可，就不能执行 `release()`，否则可用许可会凭空多出一个。已经拿到许可后，任何提前返回都要通过 `finally` 释放。[Java 21 Semaphore 文档](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/util/concurrent/Semaphore.html)

这里让补领也等待一个公平许可，持续有消息时仍能获得执行机会。定时器使用 `fixedDelay`，上一轮结束后才开始计算下一次间隔。忙时实际补领间隔可能超过 30 秒。镜像检查每次多启动一次 Docker CLI，这是本地教学版为及早发现环境故障付出的开销。若镜像检查后 Docker 才掉线，仍然可能在评测阶段得到 SYSTEM_ERROR。

### 4. 为什么保留监听线程里的同步调用

当前 `onSubmission(Message message, Channel channel)` 在接收消息的线程上调用 `handleNotification()`，等它返回后再对当前投递做 ACK 或 Reject。保持这两个方法、`recoverPending()`、`isTransient()`、`reportWithRetry()` 的原有实现。

两个消费者已经能并发调用同一个 Worker。每次进入监听方法都有自己的消息、Channel 和 delivery tag。投递编号只在收到消息的那个 Channel 内有效。如果再把工作丢进后台线程就立即返回，上一轮精心安排的“先确认重试副本，再 ACK 原消息”很容易被破坏。长任务也会让未确认时间增加，等待额度、评测、回报加起来必须考虑 Broker 的消费确认超时。[RabbitMQ 消费确认](https://www.rabbitmq.com/docs/confirms)

## 六、实验准备：让几份任务同时排队

### 1. 编译一次，后面复用同一个 JAR

在 `POJbackend/` 执行以下命令。

```powershell
mvn -pl poj-judge package "-DskipTests"
```

确认 MySQL、Docker Desktop、RabbitMQ、Eureka、Core 和 Gateway 已启动，先保持 Judge 关闭。RabbitMQ 容器若已停止，可以运行 `docker start poj-rabbit`。在 [RabbitMQ 管理页面](http://127.0.0.1:15672/) 确认主队列 `poj.judge.pending` 的 Consumers 为 0，留意旧的 Ready 消息。若有历史积压，先按正常方式处理完，再开始计时。

本次使用真实 Docker 评测。Judge 启动日志应显示 `fake=false`。通过测试账号选择一道已发布的 A+B 题，输入为两个整数，输出它们的和。建议至少有一个样例和一个隐藏用例，时间限制给 JVM 启动留出余量。若你已有能 AC 的其他题，也可以直接从页面依次提交四次同样的解答，记下每次创建的不同 ID。

### 2. 可选：在 PowerShell 一次准备四份提交

此脚本会在本地数据库创建四份真实提交。手动提交和脚本选择一种即可。登录一次，之后复用同一个观察窗口。

```powershell
$gateway = 'http://127.0.0.1:8088'
$problemId = [long](Read-Host '输入本地已发布的 A+B 题目 ID')
$credential = Get-Credential -Message '输入 POJ 测试账号和密码'
try {
    $loginBody = @{
        username = $credential.UserName
        password = $credential.GetNetworkCredential().Password
    } | ConvertTo-Json -Compress
    $login = Invoke-RestMethod -Method Post -Uri "$gateway/api/auth/login" -ContentType 'application/json; charset=utf-8' -Body ([Text.Encoding]::UTF8.GetBytes($loginBody)) -ErrorAction Stop
    if ([string]::IsNullOrWhiteSpace($login.accessToken)) {
        throw '登录响应缺少 accessToken'
    }
    $authHeaders = @{ Authorization = "Bearer $($login.accessToken)" }
} finally {
    Remove-Variable credential, loginBody, login -ErrorAction SilentlyContinue
}

$sourceCode = @'
import java.util.Scanner;

public class Main {
    public static void main(String[] args) {
        Scanner input = new Scanner(System.in);
        System.out.println(input.nextLong() + input.nextLong());
    }
}
'@

function New-PojJudgeBatch {
    $body = @{ language = 'JAVA'; sourceCode = $sourceCode } | ConvertTo-Json -Compress
    foreach ($number in 1..4) {
        $item = Invoke-RestMethod -Method Post -Uri "$gateway/api/problems/$problemId/submissions" -Headers $authHeaders -ContentType 'application/json; charset=utf-8' -Body ([Text.Encoding]::UTF8.GetBytes($body)) -ErrorAction Stop
        Write-Host "提交 $number 的 ID 为 $($item.id)"
        $item.id
    }
}

$serialIds = @(New-PojJudgeBatch)
$serialIds -join ','
```

脚本顺序创建四份记录。我们先积压再开 Judge，这样第一份判题开始时后面几份已经就绪。如果中间出现 503 或网络中断，先查看「我的提交」核对已保存的 ID，避免整批误重发。等 Outbox 都变为 SENT 且主队列 Ready 增加 4，再开始下面的实验。

## 七、实验一：从串行到并行

### 1. 串行基线

在新的 Judge 终端从 `POJbackend/` 进入模块目录。后续所有 `java -jar` 命令都在这个模块目录执行，确保相对路径能找到共享配置文件。

```powershell
Set-Location .\poj-judge
java -jar .\target\poj-judge-0.0.1-SNAPSHOT.jar --poj.judge.parallelism=1 --poj.judge.worker-id=local --poj.judge.fake=false
```

观察启动时的 `parallelism=1`。等四份提交全部进入终态，核对日志中每个 START 的 active 都为 1，下一份 START 应出现在前一份 END 之后。确认四份都正确评测，再按 Ctrl+C 正常停止 Judge。

### 2. 同样的题目，再准备四份提交

在原来的观察窗口里执行以下代码。手动操作时从前端重新创建四份，旧的终态 ID 无法再次领取。

```powershell
$parallelIds = @(New-PojJudgeBatch)
$parallelIds -join ','
```

等四条通知进入主队列。在刚才的 Judge 终端中启动两个消费者。

```powershell
java -jar .\target\poj-judge-0.0.1-SNAPSHOT.jar --poj.judge.parallelism=2 --poj.judge.worker-id=local --poj.judge.fake=false
```

重点看下面这类日志。以下 ID 和耗时都是示意值。

```text
START worker=local thread=...-1 id=105 via=rabbit active=1
START worker=local thread=...-2 id=106 via=rabbit active=2
END worker=local id=106 elapsedMs=4100 active=1
Reported submission 106 as AC
START worker=local thread=...-2 id=107 via=rabbit active=2
END worker=local id=105 elapsedMs=5300 active=1
```

这里 106 比 105 先完成，腾出额度后又开始了 107。两个线程的日志写入顺序可能交错，优先看 ID、时间及 active。END 表示评测方法结束，之后还有 HTTP 回报步骤。**两次 START 的时间区间重叠，且 active 达到 2**，说明两份提交确实在并行处理。

同时观察 RabbitMQ 主队列。Consumers 应为 2，两个消费者都忙时 Unacked 最多通常为 2。任务较快时管理页面可能来不及刷新。补领来自 HTTP，补领任务不会在 RabbitMQ 上新增 Unacked。也可能一条通知在等待许可时已被投递，所以 Unacked 和 active 的数值可以不同。

另开观察终端，在两份提交运行时查看容器。

```powershell
docker ps --filter "label=com.persimmon.poj.judge=local" --format "table {{.Names}}\t{{.Status}}\t{{.Image}}"
docker stats --no-stream
```

ACTIVE 统计的是 Java 评测方法。创建容器、写文件、删除容器、准备下一用例都需要时间，所以一次 `docker ps` 可能只捕获到一个正在运行的容器。

### 3. 用数据库核对重叠时间和总耗时

把下方示例的四个数字替换成同一批实际提交 ID。先查串行组，再换成并行组。等四条都结束后再比较。

```sql
SELECT id, status, judge_started_at, judge_finished_at,
       TIMESTAMPDIFF(MICROSECOND, judge_started_at, judge_finished_at) / 1000 AS elapsed_ms
FROM submission
WHERE id IN (105, 106, 107, 108)
ORDER BY judge_started_at, id;

SELECT COUNT(*) AS total,
       COUNT(judge_finished_at) AS finished,
       TIMESTAMPDIFF(MICROSECOND, MIN(judge_started_at), MAX(judge_finished_at))
           / 1000000 AS batch_seconds
FROM submission
WHERE id IN (105, 106, 107, 108);
```

如果 106 的开始时间早于 105 的结束时间，且 105 先开始，两个提交的数据库处理区间就有重叠。数据库区间包括领取与回报之间的通信时间，和 Java 日志里的评测耗时口径略有不同。整批耗时从第一份开始到最后一份结束，排除了你手动启动 Judge 之前的排队时间。

例如四份串行用了 20 秒，并行用了 12 秒，整批加速比约为 `20 ÷ 12 = 1.67`。同时跑两份不保证速度正好翻倍，Docker 创建容器、磁盘 I/O、JVM 启动和 CPU 调度都可能成为瓶颈。若某一组包含 CE、WA、TLE 或启动时走了延迟重试，先确认原因，再比较两组。提前结束的错误解答可能少跑了多个用例。

## 八、实验二：同时收到两个相同 ID，谁能领取到任务？

先等上一批完成，再正常停止 Judge。通过前端新提交一份正确解答，记住这次的 ID。等 Outbox 标为 SENT，确认主队列增加一条 Ready。打开主队列详情的 **Publish message**，把同一个十进制 ID 再作为纯文本投递一次。此时有两条通知指向同一条 PENDING 记录。

用并发 2 重新启动 Judge。观察日志里同一个 ID 出现两次 `Received submission`，正常情况下只有一次 START，另一份打印 `is no longer claimable`。如果有 `via=recovery`，也要把它计入这次观察。前端只有一个提交 ID，最终只有一份结果。

回看 Core 的 `SubmissionMapper.claimForWorker()`。两个消费者即使同时收到相同 ID，都要在各自的领取事务中执行类似下面的条件更新。这里是现有 SQL 的简化示意。

```sql
UPDATE submission
SET status = 'RUNNING', judge_claim_token = #{claimToken},
    judge_started_at = CURRENT_TIMESTAMP(3)
WHERE id = #{id} AND status = 'PENDING';
```

先成功提交的事务占有这次领取权。另一个事务检查到状态已经变化，更新 0 行，随后收到 HTTP 204，正常 ACK 重复通知。若第一个事务回滚，另一个事务仍有机会成功。真正的互斥发生在数据库，所以把消费者放进两个不同的 JVM 也适用。这个机制只保护同一条提交的当前领取；用户手动提交两次会生成两个新 ID，两份代码都应参与评测。

## 九、实验三：一台电脑上运行两个 Judge 进程

先等原进程空闲并正常退出。保持总并发额度为 2，把配置从一份进程乘两个消费者改为两份进程各一个消费者。分别打开两个终端，工作目录都设为 `POJbackend/poj-judge/`。

```powershell
# 终端 A
java -jar .\target\poj-judge-0.0.1-SNAPSHOT.jar --poj.judge.worker-id=judge-a --poj.judge.parallelism=1 --poj.judge.fake=false

# 终端 B
java -jar .\target\poj-judge-0.0.1-SNAPSHOT.jar --poj.judge.worker-id=judge-b --poj.judge.parallelism=1 --poj.judge.fake=false
```

两个进程都使用同一个主队列、共享服务令牌和 Eureka 注册中心。Judge 是非 Web 应用，无须为第二个进程分配 HTTP 端口。等主队列 Consumers 为 2，再从观察窗口执行 `$multiIds = @(New-PojJudgeBatch)` 或手动提交几份正确解答。

1. 对照两个终端的 `worker=judge-a`、`worker=judge-b` 和提交 ID。每个 JVM 只能看到自己的 active，单个终端最多为 1，两个合起来最多为 2。
2. 在 Docker 里观察标签，确认两个进程正在管理不同的容器。每个 ID 由实际成功领取它的那一方处理。
3. 等 A 完成手头任务后正常停止 A，保持 B 运行。再提交一份代码，确认 B 仍能领取、判题并回报。恢复 A 后，RabbitMQ 会再次有两个消费者。
4. 可选地在 A 正常运行时，用另一个终端再启动同名 `judge-a`。同一用户目录下第二个进程应在批量清理前提示 `Worker ID already running` 并退出。检查原来的 A 仍在运行。

```powershell
docker ps --filter "label=com.persimmon.poj.judge=judge-a"
docker ps --filter "label=com.persimmon.poj.judge=judge-b"
```

这里有两个独立的限额。每个 JVM 有自己的 Semaphore，也有自己的 30 秒补领定时器。两个进程各设 2 时，整机总上限就是 4。要保持整机预算，需把各进程额度相加。两份 JVM 还会各自加载框架和维护连接，因此同一台机器上先用单进程双消费者更简单。

如果某个 Judge 在领取成功后突然退出，RabbitMQ 可以重新投递未确认消息，但数据库中该任务可能已经 RUNNING。另一方会得到 204，并不会获得之前那份任务的凭证。现有架构依旧通过后续补领触发 20 分钟过期收尾。增加消费者解决处理能力问题，已经领取的任务能否恢复仍取决于上一阶段的任务状态设计。

## 十、收尾与排查

等在跑的提交结束，正常停止实验进程。若使用了脚本，关闭观察窗口或执行下面一行清理令牌变量。

```powershell
Remove-Variable authHeaders -ErrorAction SilentlyContinue
```

回到 `POJbackend/`，以后仍然可以用一条命令启动。默认是一个 local 进程、两个消费者。

```powershell
mvn -pl poj-judge spring-boot:run
```

需要临时降到 1 时，用下面的命令替代上面这条。

```powershell
mvn -pl poj-judge spring-boot:run "-Dspring-boot.run.arguments=--poj.judge.parallelism=1"
```

如果你让某个实验进程异常退出，下次用相同 Worker ID 启动才能识别它留下的容器。排查时先核对标签和进程归属。正常运行期间按每次创建的唯一容器名清理，只有初始化时会批量清理自己的标签。

| 现象 | 优先检查 |
| --- | --- |
| Consumers 已经是 2，但总是 active=1 | 确认旧的 synchronized 已去掉、确有不同 ID 同时积压，核对启动日志里的 parallelism |
| 两个终端只能启动一个 | 确认 worker-id 不同。空锁文件即使存在也可以重新取得锁 |
| 启动时提示 Docker image inspect failed | 检查 Docker Desktop 的 Linux 引擎和本地镜像，执行 `docker image inspect eclipse-temurin:21-jdk-jammy` |
| 评测时出现大量 TLE 或 SYSTEM_ERROR | 先降到 1 复测同一道题，对照容器资源和 Docker CLI 超时，再决定合适的并发数 |
| Unacked 比 active 大 | 可能正在等许可、领取、回报或等待重试副本确认。用同一 ID 的日志定位阶段 |
| 同一 ID 出现两次 START | 先核对是否实际为不同提交、是否手动重置过数据库状态，以及所有 Core 是否使用同一个数据库和条件更新 |
| 观察到 3 份以上同时运行 | 核对是否启动了多份 Judge，确认补领和消息入口都调用了同一个带信号量的 processOne |

本轮最值得记录的结果是串行和并行两批的耗时、判题结果是否一致，以及同一 ID 重复投递后实际进入 evaluate 的次数。用这三项判断你的并发设计是否同时满足吞吐、资源限制和正确性。
