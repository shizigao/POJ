# 从零理解 POJ 的 Java 判题和 Docker 沙箱

这篇是 [Java 判题和 Docker 沙箱](<./Java 判题和 Docker 沙箱.md>) 的配套讲解。实现篇给出要写的代码，这篇解释每段代码为什么存在、输入和输出是什么，以及它跑在什么地方。可以先跟着一道 `A + B` 题走完流程，再回头读类和配置。

当前仓库已有 [JudgeConfig](../../src/main/java/com/persimmon/pojbackend/config/JudgeConfig.java)、[JudgeWorker](../../src/main/java/com/persimmon/pojbackend/judge/JudgeWorker.java)、[SubmissionMapper](../../src/main/java/com/persimmon/pojbackend/mapper/SubmissionMapper.java) 和 [application-judge.yml](../../src/main/resources/application-judge.yml)。下文的 `DockerJavaJudge` 和 `DockerRunner` 对应实现篇里的代码块，可以一边看讲解，一边对照那两个代码块阅读。

## 1. 一个提交为什么会变成 AC

假设用户提交了一段 Java 程序，它从标准输入读两个整数，再用 `System.out.println(a + b)` 输出和。后台有两条用例。

| 用例 | 输入 | 标准答案 | 谁能查看 |
| --- | --- | --- | --- |
| 1 | `2 3` | `5` | 用户可在题目详情中看样例 |
| 2 | `10 -4` | `6` | Worker 判题时从数据库读取 |

提交后，API 先把源码和题目 ID 保存到 MySQL，状态设为 `PENDING`，然后返回提交 ID。Worker 在后台找到这条记录，把它改为 `RUNNING`，取出题目限制和用例。它编译一次，得到 `program.jar`，随后用两个独立的运行容器分别跑两条用例。Worker 从容器收回程序实际输出，在容器外与标准答案比较。两次都对才写 `AC`。

```mermaid
sequenceDiagram
    participant U as 用户
    participant A as Web API
    participant D as MySQL
    participant W as 判题 Worker
    participant C as Docker Linux 容器
    U->>A: 提交 Java 源码
    A->>D: 保存源码并写 PENDING
    A-->>U: 返回提交 ID
    W->>D: 领取，改为 RUNNING，读取题目和用例
    W->>C: 编译容器读取 Main.java
    C-->>W: 返回 program.jar
    loop 每条用例启动一个新容器
        W->>C: 提供只读 JAR 和本条用例输入
        C-->>W: 返回实际输出和运行状态
        Note over W: 在 Worker 中比较标准答案
    end
    W->>D: 写入 AC 或首个失败结果
    U->>A: 查询提交详情
    A->>D: 按提交 ID 和当前用户 ID 查询
    A-->>U: 返回当前状态
```

假如第 1 条输出正确，第 2 条输出 `5`，最终结果就是 `WA`。如果第 1 条已经失败，Worker 会直接写失败结果，省掉后续用例的执行。两条都跑到时，共启动 **1 个编译容器 + 2 个运行容器**。编译失败时只会有编译容器。

这里有两个容易混淆的地方。API 的 HTTP `201 Created` 表示提交记录创建成功，判题是否通过要看该记录后来变成什么状态。Worker 和 API 也无需相互发 HTTP 请求，它们各自从 MySQL 读写同一条记录。

## 2. 哪些东西要安装，哪些来自现有依赖

这套实现**没有给 `pom.xml` 增加新的判题库**。它借用了你已有的 Spring、MyBatis 和 Java 21，再通过本机的 Docker 命令启动容器。[项目 POM](../../pom.xml)

| 在代码里看到的名字 | 来自哪里 | 在这套判题中的用途 |
| --- | --- | --- |
| `@Component`、`@Configuration`、`@Profile`、`@Value` | 项目已有的 Spring Framework | 创建对象、按 Profile 启用对象、读取配置 |
| `@EnableScheduling`、`@Scheduled` | 项目已有的 Spring Framework | 定时调用 Worker 的 `poll()` |
| `@Mapper`、`@Select`、`@Update`、`@Param` | 已有 MyBatis-Plus starter 引入的 MyBatis | 把 Java 接口的方法映射到 SQL |
| `BaseMapper<Submission>`、`Wrappers` | 已有 MyBatis-Plus | 复用 `selectById`、按题号查用例等数据库操作 |
| `Logger`、`LoggerFactory` | Spring Boot 已有的日志依赖 SLF4J | 记录 Worker 初始化失败、任务异常等信息 |
| `Files`、`Path`、`ProcessBuilder`、`Duration`、`Instant` | JDK 标准库 | 读写临时文件、启动命令行程序、计算时间 |
| `FutureTask`、`AtomicBoolean`、`Thread.startVirtualThread` | JDK 标准库，示例使用 Java 21 | 同时读取两条输出流，并在线程间通知超限 |
| `docker`、Docker Desktop、Temurin 镜像 | Maven 之外的本机工具和镜像 | 创建 Linux 容器，在容器内提供 `javac`、`java` 和 `jar` |

Maven 负责构建 **POJ 的 Java 后端**。用户提交的源码不会参与 Maven 构建。判题时由容器里的 `javac` 单独编译它。这样你可以在 Windows 跑后端，同时让学生代码统一在 Linux 的 JDK 环境里执行。 [MyBatis Java API](https://mybatis.org/mybatis-3/java-api.html) · [Java 21 虚拟线程](https://docs.oracle.com/en/java/javase/21/core/virtual-threads.html) · [Eclipse Temurin 镜像](https://hub.docker.com/_/eclipse-temurin)

## 3. 为什么有两个 Spring 进程和两个配置文件

普通启动时，Spring Boot 读取 [application.yml](../../src/main/resources/application.yml)，Web API 用 `8080`。用 `judge` Profile 启动第二个进程时，它还会读取 [application-judge.yml](../../src/main/resources/application-judge.yml)。第二份配置覆盖端口和监听地址，仍沿用默认配置里的 MySQL 连接。两个进程都由同一个后端工程启动，分别承担接收提交和执行任务的工作。 [Spring Boot Profiles](https://docs.spring.io/spring-boot/reference/features/profiles.html) · [外部配置](https://docs.spring.io/spring-boot/reference/features/external-config.html)

```powershell
# 普通 Web API 进程
mvn spring-boot:run

# 在另一个终端启动判题进程
mvn spring-boot:run '-Dspring-boot.run.profiles=judge'
```

| 配置 | 在本项目中的效果 |
| --- | --- |
| `server.address: 127.0.0.1`、`server.port: 8081` | 当前 Worker 进程仍会启动 Spring Web 服务。它在本机回环地址上监听，避免和 8080 冲突。Worker 执行判题并不经过 8081。 |
| `fake: ${POJ_JUDGE_FAKE:false}` | 读取环境变量 `POJ_JUDGE_FAKE`，缺省值是 `false`。设成 `true` 时，领取后直接写 `AC`，用于验证队列流程。 |
| `work-root: ${POJ_JUDGE_WORK_ROOT:./target/poj-judge-work}` | 设置宿主机上的临时文件根目录。缺省路径相对于 Worker 的工作目录。 |
| `image: eclipse-temurin:21-jdk-jammy` | 让执行器知道创建容器时使用哪个镜像。设置这一项本身不会拉取镜像。 |

读 `JudgeConfig` 时可以把三个注解拆开理解。

1. `@Configuration` 让 Spring 把这个类当作配置。
2. `@Profile("judge")` 指定只有启用 `judge` 的进程才加载它。Worker 和执行器也有这个条件。
3. `@EnableScheduling` 让 Spring 发现并调度 `@Scheduled` 方法。虽然 `JudgeConfig` 的类体是空的，这个注解仍有作用。

`JudgeWorker` 的 `@Component` 表示由 Spring 创建这个对象。构造方法里的 Mapper 和执行器是要交给它使用的对象，由 Spring 注入。`@Value("${poj.judge.fake:false}")` 则把配置值注入给 `fake` 参数。应用准备好以后，`@Scheduled(fixedDelay = 1000)` 让 Spring 在上一次 `poll()` 结束一秒后再调用它，所以这一个定时方法会逐份处理提交。一次判题花了 8 秒，下一轮大致在这轮开始后的第 9 秒启动。 [Spring 定时任务](https://docs.spring.io/spring-framework/reference/integration/scheduling.html)

固定结果模式跳过 Docker 执行，但会真实地修改 MySQL 中领到的记录。用它练习时请使用专门的本地测试库。你可能在页面上很难正好看到短暂的 `RUNNING`，可以查 `judge_started_at` 和 `judge_finished_at` 确认两个阶段确实发生过。

## 4. MySQL 怎样当一个简单的任务队列

可以把 `submission` 表理解成一份待办清单，每行的 `status` 表示进度。 [判题表迁移](../../sql/v4_judge.sql)

| 方法 | 做什么 | 返回值表达什么 |
| --- | --- | --- |
| `nextPendingId()` | 查询最小的待判 ID | `Long` 有值时表示找到了候选任务，`null` 表示队列为空 |
| `claim(id)` | 将匹配 `id` 和 `PENDING` 的记录改成 `RUNNING` | 受影响行数是 `1` 才算领取成功 |
| `finish(id, status)` | 将仍是 `RUNNING` 的记录写成判题终态 | 返回 `0` 表示写回时已经找不到符合条件的记录 |
| `recoverExpired()` | 将开始超过 20 分钟且仍在 `RUNNING` 的记录置为 `SYSTEM_ERROR` | 返回这次收尾的记录数 |

最重要的是领取时的条件更新。

```sql
UPDATE submission
SET status = 'RUNNING', judge_started_at = CURRENT_TIMESTAMP(3)
WHERE id = #{id} AND status = 'PENDING'
```

这段是 Mapper 里的 SQL，`#{id}` 由 MyBatis 绑定到 `@Param("id")` 指定的参数。在 MySQL 控制台练习时，可以用具体的数字代替占位符。查询只找到了候选 ID，更新才完成领取。假如一个进程在查询后停顿，另一个进程已经改了这行状态，前者的更新就会影响 `0` 行。整个任务的编译和运行期间，数据库里只保留一行 `RUNNING` 状态，Worker 无需一直占用事务。 [MyBatis SQL 映射](https://mybatis.org/mybatis-3/sqlmap-xml.html)

两组新索引用来支持两个常见条件。 `(status, id)` 服务于按状态找最早的任务，`(status, judge_started_at)` 服务于按状态和开始时间检查遗留项。这 20 分钟是 Worker 崩溃后的恢复阈值。用户程序的单用例限时来自题目的 `time_limit_ms`，通常只有几秒。过期恢复发生在 Worker 后续成功轮询时，MySQL 不会在后台自行把状态改掉。 [MySQL 联合索引](https://dev.mysql.com/doc/refman/8.4/en/multiple-column-indexes.html)

领取条件虽然可以拦住重复领取，这份教程的 Worker 整体仍按同一 Docker 环境只启动一个来设计。它会按统一标签清理遗留容器，多实例共用标签会互相影响。
