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

## 5. Java 究竟怎么连上 Docker

先分清三个东西。**镜像**是一套启动所需的文件，这里包含 Linux 用户空间和 JDK。**容器**是用这套文件创建的一次运行环境，可以反复从同一个镜像创建。**Docker Engine**负责创建和管理容器，`docker` 是给它发指令的命令行客户端。Windows 上用 Docker Desktop 的 Linux 容器模式时，Linux 容器由 Docker Desktop 提供的 Linux 环境运行。 [Docker 容器入门](https://docs.docker.com/learn/content/what-is-a-container/) · [Docker Desktop Windows 权限与 Linux VM](https://docs.docker.com/desktop/setup/install/windows-permission-requirements/)

```text
Spring Worker 进程
    │ 用 JDK 的 ProcessBuilder 启动
    ▼
Windows 上的 docker 命令行进程
    │ 通过当前 Docker context 指向的连接向引擎发指令
    ▼
Docker Desktop 的 Linux 引擎
    │ 创建容器并启动容器内的 /bin/sh
    ▼
编译容器中的 javac，或运行容器中的 java Main
```

`DockerRunner.cli()` 主要做的就是下面这件事。实际代码会用列表拼出不同子命令。

```java
List<String> command = List.of("docker", "start", "--attach", containerName);
Process process = new ProcessBuilder(command).start();
```

可以把它理解为 Java 代你执行了一条 Docker 命令。每个字符串是一个参数，`docker` 需要能被启动 Worker 的系统环境找到。Java 拿到的 `Process` 对象代表本机的 **Docker CLI 进程**。容器里的 Java 程序由引擎管理，结束 Docker CLI 进程后，Worker 还要单独确认和清理容器。 [Java ProcessBuilder](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/lang/ProcessBuilder.html) · [Docker contexts](https://docs.docker.com/engine/manage-resources/contexts/)

| Docker 命令 | 在示例中对应什么阶段 |
| --- | --- |
| `docker create` | 按指定镜像、名字、挂载和资源限制创建容器，里面的程序暂时还没开始 |
| `docker start --attach` | 启动它，并把容器运行期间的输出送回 CLI |
| `docker inspect --format …` | 向引擎询问容器状态、开始与结束时间、退出码和内存耗尽标记 |
| `docker kill` 与 `docker wait` | 在看门狗超时且容器仍运行时发出终止请求，等待容器结束 |
| `docker rm -f` | 在 `finally` 中清理本次创建的实例，必要时强制停止 |
| `docker ps -aq --filter label=…` | 用项目标签查找遗留容器，包括已经退出的容器 |

代码用随机 UUID 为每次创建生成名字，便于之后精确查询和删除同一个实例。标签 `com.persimmon.poj.judge=local` 只用来区分资源归属。当 Worker 重启，需要查找之前遗留的实例时，Docker 按标签筛选。 [Docker create](https://docs.docker.com/reference/cli/docker/container/create/) · [Docker start](https://docs.docker.com/reference/cli/docker/container/start/) · [Docker inspect](https://docs.docker.com/reference/cli/docker/container/inspect/)

Docker CLI 连用的是 Docker 引擎的连接，与 Web API 的 8080、Worker 的 8081 或 MySQL 的 3306 都是各自独立的通道。容器的 `--network none` 限制的是容器内提交程序的网络访问。宿主机上的 Docker CLI 仍能管理它，Worker 也仍能在容器外访问 MySQL。

## 6. 编译阶段和运行阶段怎样传文件

`DockerJavaJudge.evaluate()` 负责决定**跑什么**。它查出题目和用例、保存文件、叫执行器编译或运行，最后对照答案。`DockerRunner.run()` 负责**怎么启动和收尾**。它只接收挂载、固定命令、资源限制，返回运行结果；题目 ID、标准答案和判分逻辑都由上层负责。

### 编译一次

1. Worker 将 MySQL 里的源码以 UTF-8 写到宿主机临时目录下的 `Main.java`。
2. Worker 创建一个编译容器，用只读绑定挂载把这个文件映射成容器里的 `/Main.java`。绑定挂载就是把宿主机上的某个文件放到容器可见的指定路径。对于同一个文件，宿主机路径可能是 `E:\…\Main.java`，容器内的路径则是 `/Main.java`。
3. 容器内的固定脚本让 `javac` 把源码编成 `.class`。其中 `-encoding UTF-8` 指定源码编码，`-proc:none` 关闭注解处理，`-d /tmp/classes` 指定编译产物目录。`test -f` 检查是否存在默认包的 `Main.class`，随后用 JDK 的 `jar` 命令打包。
4. `cat /tmp/program.jar` 以原始字节把 JAR 写到标准输出。Worker 从附加输出读回这些字节，再在宿主机写成 `program.jar`。编译报错走错误输出，和 JAR 的字节流分开。
5. 编译容器删除。下一步仍可读到宿主机保存的 JAR。

`javac` 负责把源文件变成 JVM 能加载的字节码，`jar` 负责把一组文件打包，`java` 才是启动 JVM 运行程序的命令。`|| exit 65` 是固定脚本的约定，左边失败时用退出码 65 结束，Worker 据此把这次编译判为 `CE`。用到的 Linux 脚本是项目代码里的固定字符串，提交的源码通过文件传入。 [javac 手册](https://docs.oracle.com/en/java/javase/21/docs/specs/man/javac.html) · [JDK jar 手册](https://docs.oracle.com/en/java/javase/21/docs/specs/man/jar.html) · [Docker 绑定挂载](https://docs.docker.com/engine/storage/bind-mounts/)

### 每个用例单独运行

Worker 把当前用例的输入写入宿主机的 `stdin.txt`，再创建运行容器，只读挂载这个文件和已经生成的 JAR。容器内真正执行的命令可以简化理解成下面这样。实际代码还有 JVM 参数。

```sh
exec java -cp /program.jar Main < /stdin.txt
```

`-cp /program.jar` 告诉 Java 到这个 JAR 里找类。`Main` 是程序入口的类名。 `< /stdin.txt` 是容器内的 shell 重定向，把该文件接到程序标准输入，因此用户代码里 `new Scanner(System.in)` 可以读到两个整数。 `exec` 让 shell 进程被 Java 进程替换，Docker 的 `--init` 仍在容器中负责协助管理子进程。程序用 `System.out.println` 输出的内容会沿 Docker 附加输出返回。 [Java 启动命令](https://docs.oracle.com/en/java/javase/21/docs/specs/man/java.html) · [Docker 运行参数](https://docs.docker.com/reference/cli/docker/container/run/)

这也解释了一个小细节。宿主机的 Java 会关闭 Docker CLI 的输入流，因为这份实现从文件给程序提供输入。它要做的是**接收**容器输出。标准答案一直在 Worker 读取的用例对象里，从来无需挂载到运行容器。隐藏用例的当前输入必须给待测程序才能运行，后端只把最终状态给用户。

每个用例用新容器时，共享的是同一个镜像和只读 JAR。某次运行产生的临时文件及其运行环境随容器销毁。每次额外花一点容器启动时间，换来更直观的清理边界。Worker 在整份提交结束后，还会在 `finally` 中删除宿主机临时目录里的三个文件及目录本身。强制关闭 Worker 时，可能需要下次启动回收遗留容器，并人工清理已经结束的任务目录。

## 7. “沙箱”具体限制了什么

这里的沙箱就是为每次编译或运行配置的受限 Linux 容器。Linux 的命名空间负责隔离进程和网络等视图，控制组负责限制资源，Docker 帮我们把这些设置应用到容器上。 [Docker Engine 安全](https://docs.docker.com/engine/security/) · [Docker 资源限制](https://docs.docker.com/engine/containers/resource_constraints/)

| 示例里的选项 | 直观解释 |
| --- | --- |
| `--user 10001:10001` | 用指定数字 UID 和 GID 运行容器进程，使它以非 root 身份工作 |
| `--cap-drop ALL`、`--security-opt no-new-privileges=true` | 去掉额外的 Linux 能力，并限制进程通过启动新的程序获得更高权限 |
| `--network none` | 不给容器连接可访问外部网络的 Docker 网络 |
| `--read-only`、只读 `--mount` | 根文件系统只读，挂入的源码、JAR 和输入文件也只读。两份配置分别保护镜像文件系统和挂载文件 |
| `--tmpfs /tmp:size=16m,...` | 单独提供有大小上限的可写临时目录，交给编译器和程序使用 |
| `--cpus 1`、`--memory`、`--memory-swap` | 限制 CPU 额度和容器总内存。示例令内存上限和内存加 swap 的上限相等 |
| `--pids-limit 64`、`--init` | 限制任务创建数量，并通过容器 init 协助管理子进程 |
| `--log-driver none` | 不把程序输出持续保存到 Docker 的容器日志里，Worker 在运行时通过附加流读取 |

堆大小和容器总内存也是两个概念。`-Xms8m` 设置 JVM 初始堆大小，容器的 `--memory` 还要覆盖 JVM 本身和程序用到的其他内存。比如题目填得很小，用户程序即使计算量不大，也可能因 JVM 启动或运行所需的内存而失败。 [Docker 资源限制](https://docs.docker.com/engine/containers/resource_constraints/) · [Java 虚拟机选项](https://docs.oracle.com/en/java/javase/21/docs/specs/man/java.html)

对这份 POJ 示例，Docker 控制权在 Worker 进程手里，执行容器只拿到当前任务所需的文件。数据库连接、JWT 密钥、项目目录和 Docker 控制接口都无需交给待测程序。本机学习版和面向陌生用户的部署有不同的边界，后者应把 Worker 的执行环境单独部署并继续加固。 [Docker 守护进程的控制面](https://docs.docker.com/engine/security/)

## 8. 为什么读输出和计时的代码比较长

### 三条流与两个读取任务

标准输入是程序读数据的入口，标准输出是正常结果的出口，标准错误是诊断信息的出口。Java 这边的命名是从父进程看过去的。

| 对象 | 数据往哪里流 |
| --- | --- |
| `Process.getOutputStream()` | Worker 写入，子进程从它的 stdin 读 |
| `Process.getInputStream()` | 子进程写 stdout，Worker 从这里读 |
| `Process.getErrorStream()` | 子进程写 stderr，Worker 从这里读 |

如果只等子进程结束再读输出，输出管道装满时，子进程可能在等待有人取走数据，父进程却在等待子进程退出。只读 stdout 也可能遇到 stderr 被写满。示例用两个 `FutureTask<byte[]>` 分别读，两条轻量的 Java 21 虚拟线程分别运行它们。主线程同时检查子进程是否退出，结束后用 `get()` 拿回字节。一个任务在读时发现超限，就用两者共享的 `AtomicBoolean` 通知主线程停止等待。 [Java ProcessBuilder](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/lang/ProcessBuilder.html) · [虚拟线程](https://docs.oracle.com/en/java/javase/21/core/virtual-threads.html)

`readNBytes(limit + 1)` 多读一个字节是为了区分「刚好达到上限」和「再多了一点」。编译阶段对每条流设 1 MiB 上限，因为 stdout 要传 JAR。运行阶段对每条流设 128 KiB 上限。运行时 stdout 或 stderr 任一超限就判 `OLE`，无需将多余字节全部保存在内存里。 [InputStream.readNBytes](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/io/InputStream.html#readNBytes(int))

### 三类时间各自负责一件事

| 时间 | 在仓库里怎么确定 |
| --- | --- |
| 题目的每用例限时 | 读取题目的 `timeLimitMs`，和 Docker 报告的 `FinishedAt - StartedAt` 比较。包含容器启动后的入口和 JVM 启动时间。 |
| Worker 等 Docker CLI 的时间 | 用 `System.nanoTime()` 计算本地等待预算。执行附加命令的预算是题目限时再加 5 秒，创建、查询等控制命令另有 5 秒上限。 |
| 遗留提交的恢复时间 | MySQL 记录提交被领取的时间，Worker 以后发现超过 20 分钟仍是 `RUNNING` 时将其以系统错误收尾。 |

比如限时是 1000 ms，Docker 报告程序那次运行用了 1300 ms，即使程序最后正常退出，依然判 `TLE`。如果它一直未退出，附加命令等待预算耗尽，Worker 会查询容器状态并在需要时终止它。毫秒限制决定判定，容器的实际终止可能要等看门狗触发。Docker 连不上、容器没正常启动或无法读取运行状态时，则由 Worker 以 `SYSTEM_ERROR` 收尾。 [Docker inspect](https://docs.docker.com/reference/cli/docker/container/inspect/) · [System.nanoTime](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/lang/System.html#nanoTime())

### 运行结果、判分结果和数据库状态

代码里的 `record` 是用来携带一组值的 Java 类型。读这个模块时可以从内到外看三种数据。

- `Capture` 保存本机 Docker 命令的退出码、stdout、stderr 和等待结果。
- `State` 来自 Docker Engine 描述的容器状态。 `Result` 是 `DockerRunner` 综合输出和容器状态后交给上层的数据。
- `JudgeVerdict` 是一个 `enum`，列出允许写回的判题终态。最后由 Mapper 把类似 `AC` 的名字写到数据库。

`DockerJavaJudge.check()` 先看输出是否超限，再看是否超时，然后看内存耗尽或非零退出。只有正常结束，才用 UTF-8 解码 stdout，与预期字符串比较。比较时把 `CRLF` 换成 `LF`，双方各去掉至多一个末尾换行。这样预期是 `"5"` 时，实际 `"5\n"` 可过，实际 `"5 \n"` 仍是 `WA`。程序把正确答案写到 stderr 时，stdout 里没有那个答案，照样会比较失败。

## 9. 读代码时先跟这几个方法

第一次打开实现篇，可以按调用关系从外往里读。先只追正常完成的路径，再回来读超时和清理分支。

```text
SubmissionService.create()
    → 保存 PENDING

JudgeWorker.poll()
    → SubmissionMapper.nextPendingId()
    → SubmissionMapper.claim()
    → DockerJavaJudge.evaluate()
         → 查题和查用例
         → DockerRunner.run()  编译一次
         → DockerRunner.run()  每个用例一次
         → DockerJavaJudge.check()  比较输出
    → SubmissionMapper.finish()
```

读到 `try/finally` 时，问自己「这里创建了什么资源，谁负责收回」。执行器创建容器，执行器负责移除；判题器创建宿主机任务目录，判题器负责清理；Worker 改成 `RUNNING`，它负责写终态或在未来轮询时收尾。 `IOException` 代表文件或进程通信之类的操作失败，`InterruptedException` 提醒 Worker 停止等待；示例在中断时保留线程的中断标记，把还在 `RUNNING` 的记录交给过期恢复逻辑处理。

排查时也可以沿着这张图缩小范围。

| 现象 | 先看哪一步 |
| --- | --- |
| IDE 在 `DockerJavaJudge` 上提示找不到类 | 当前仓库的 Worker 已经引用这个类。确认实现篇中的两个执行器类都保存到了 `com.persimmon.pojbackend.judge` 包下。 |
| 记录一直 `PENDING` | 看第二个进程是否启用了 `judge`，与 Web API 是否连同一个库，以及 Worker 初始化 Docker、清理遗留容器时是否报错。 |
| 数据库提示 `judge_started_at` 不存在 | 核对运行中的数据库是否执行了 `v4_judge.sql`。 |
| PowerShell 能找到 Docker 命令，Worker 报初始化失败 | 用启动 Worker 的同一个终端执行 `docker info`。区分「找到客户端」和「客户端连接到了 Linux 引擎」。从 IDE 启动时还要核对它使用的环境。 |
| 能创建容器，但读不到 `/Main.java` 或 `/stdin.txt` | 检查 `work-root` 是否是 Docker Desktop 能访问的宿主机目录，并确认只读挂载的目标路径与固定命令一致。 |
| 自己觉得输出对，结果是 `WA` | 拿公开样例单独比较，核对 stdout、换行、空格和 UTF-8 编码。 |
| 关闭 Worker 后记录仍是 `RUNNING` | 重启 Worker 后，超过恢复阈值的记录才会被后续轮询收尾。 |

## 10. 几个可以单独验证原理的小实验

### 实验一：看清 Java 怎样启动一个外部程序

打开 JDK 自带的 `jshell`，逐行输入下面几行。这里用短小的 `java -version` 演示子进程，不用 Docker，也不连接数据库。

```java
var child = new ProcessBuilder("java", "-version").start();
var message = new String(child.getErrorStream().readAllBytes());
System.out.println(message);
System.out.println(child.waitFor());
```

一般能看到版本文字和退出码 `0`。这条命令把版本信息写到 stderr，所以这里读 `getErrorStream()`。它的输出很少，适合用这几行演示；判题执行器需要同时读取两个流并限制大小。

### 实验二：观察 Docker 实例和镜像的区别

先确认 `docker info --format '{{.OSType}}'` 输出 `linux`，且已经按实现篇拉取 Temurin 镜像。然后在 PowerShell 里执行下面的示例。它启动一个短命容器，容器内的 `cat` 只把刚收到的输入原样输出。

```powershell
'2 3' | docker run --rm -i --pull never --network none --read-only --user 10001:10001 --entrypoint /bin/cat eclipse-temurin:21-jdk-jammy
```

预期看到 `2 3`。这个练习通过 `-i` 把 PowerShell 管道接到容器 stdin。POJ 用文件重定向给当前用例提供 stdin，两种方式对于程序读取标准输入都能工作。执行结束后，`--rm` 清理该容器，镜像仍在。POJ 的实现要在退出后先查看时间和状态，所以它在查询完成后再主动删容器。

### 实验三：只观察 MySQL 中的状态流转

等你在本地测试库跑通固定结果模式，把下面的 `42` 换成你的测试提交 ID，执行只读查询。

```sql
SELECT id, status, judge_started_at, judge_finished_at
FROM submission
WHERE id = 42;
```

试着在读代码时预测是谁写了哪个值。创建提交时，API 写 `PENDING`。领取后，`claim` 把状态改为 `RUNNING` 并填开始时间。 `finish` 写最终状态和完成时间。在固定结果模式下这条记录变成 `AC`，两个数据库字段已经填写，这就验证了任务流程。之后切到真实模式，再用同一道题提交一份正确代码和一份错误答案，验证真正的执行与比对。

完成这三个练习后，可以试着自己复述整条链路。从用户点提交，到 MySQL 保存任务，再到 Worker 调用 Docker 编译、逐条运行、比较输出，最后由用户查询写回的结果。复述时如果卡在某个环节，就回到对应的小节，把那个环节的输入、输出和负责的类写在纸上。
