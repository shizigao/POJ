# 第 21 篇 · 多语言判题：先重构 Java，再接入 C++17 和 Python 3.12

同一道 A+B 题，分别用 Java、C++、Python 提交。三次提交应该各有自己的提交编号、源代码和判题结果。三份都 AC，排行榜仍然只增加一道首次通过的题目。换语言不应该改变题目的输入输出，也不应该改变之前学过的任务领取、消息确认和 SSE 推送。

这次分三个小目标，每个阶段都能独立检查。

1. **先只支持 Java。** 把现有 DockerJavaJudge 里和 Java 有关的内容搬到策略类。原来的 Java 页面、历史提交和 Judge 结果保持可用。
2. **先让 Judge 跑通另外两种语言。** 只增加两个策略，配好两个镜像，用独立测试入口验证，不必每次改命令都经过登录、RabbitMQ 和数据库。
3. **最后开放提交入口。** Core 收紧到明确的三种合法值，Vue 增加选择器和分语言的临时草稿，再通过原来的 SSE 查看结果。

沿用 Java 21、Maven、Docker Desktop 的 Linux 容器。无需改数据库表、引入编译器 SDK 或在 Windows 上安装 g++ 和 Python 来执行用户提交。下文命令默认从 `E:\Projects\POJ\POJbackend` 开始。修改 Judge 前先等正在执行的任务收尾，正常停止旧 Judge。不要让只有 Java 能力的旧消费者领取新语言的任务。

## 一、沿着一份提交走一遍

先在 IDEA 搜索 JAVA。当前有三个位置真正限制了语言。

| 位置 | 现在的行为 | 本章的改法 |
| --- | --- | --- |
| POJfrontend/src/views/ProblemDetailView.vue | 模板和请求体都写死 JAVA | 下拉框选择语言，请求发送约定代码 |
| poj-core 的 dto/CreateSubmissionRequest.java | @Pattern 只接受 JAVA | 白名单接受 JAVA、CPP、PYTHON |
| poj-judge 的 judge/DockerJavaJudge.java 和 DockerRunner.java | 前者检查 JAVA 并包含 javac 脚本，后者只持有一个镜像 | 公共判题流程选择语言策略，每次运行显式指定镜像 |

再看几处**无需修改**的代码，理解为什么本次重构的范围可以很小。

- `sql/v3_submission.sql` 已有 `language VARCHAR(16) NOT NULL`，足够存放三个标识。旧 Java 记录继续叫 JAVA，不能把它们改成 Java 21。
- SubmissionService.create 已经调用 row.setLanguage(request.language())，提交和 Outbox 继续在同一个事务内创建。RabbitMQ 中仍然只发送提交 ID。
- InternalJudgeTaskService.claim 已把 submission.getLanguage() 放进 JudgeTaskVO。Judge 端的 dto/JudgeTask.java 也已经有 String language。Worker 领取后才知道具体语言。
- 结果仍是 AC、WA、CE、RE、TLE、OLE、SYSTEM_ERROR。SubmissionSummaryVO 和提交详情会显示保存的语言代码，第 20 篇 SSE 只推送状态。排行榜仍按用户和题号去重，限流仍按用户计算。

约定三种标识。代码中的 CPP 是本项目选择的协议值，C++17 是给用户看的名称。

| 页面名称 | 请求 language | 源文件 | 准备产物 | 每个用例启动什么 |
| --- | --- | --- | --- | --- |
| Java 21 | JAVA | Main.java | program.jar | JVM 加载 Main |
| C++17 | CPP | main.cpp | program.bin | Linux 原生可执行文件 |
| Python 3.12 | PYTHON | main.py | program.pyc | CPython 解释器运行字节码 |

### 1.1 先区分“变化的地方”和“不变的地方”

如果把 DockerJavaJudge 复制两份，会同时复制 Worker 文件锁、孤儿容器清理、资源限制、输出比较、超时处理等逻辑。将来修复一个换行符比较问题就得同步改三次。我们只把语言差异拆出来。

```text
JudgeWorker                 领取、并发名额、重试、结果回报
    ↓
DockerJudge                 选策略、准备一次、每个用例一个新容器、比较答案
    ├─ LanguageRegistry     从 JAVA / CPP / PYTHON 找到对应策略
    │    ├─ JavaLanguage
    │    ├─ CppLanguage
    │    └─ PythonLanguage
    └─ DockerRunner         组装 Docker CLI 参数、收集字节、inspect、清理
```

假设题目有 5 个用例，全部通过时，每种语言都创建 1 个准备容器和 5 个运行容器。若第 2 个用例 WA，就只用了 3 个容器。所有用例共享的是同一份只读产物，每次运行的进程和临时目录都重新创建。

本章使用**策略模式**。Java 接口描述一道题的准备方式和启动方式，具体策略提供不同的实现。Spring 负责创建这些对象，注册表按标识查找现成对象。这里没有必要再写一个每次都 new 策略的工厂。公共流程保留在 DockerJudge，负责按顺序调用策略。

## 二、第一阶段，先抽出 Java 策略

第二至第六节的 Java 文件都在 `POJbackend/poj-judge/src/main/java/com/persimmon/pojjudge/judge/`。先做完第二至第四节再编译，中途存在暂时的签名不匹配是正常的。

### 2.1 新建 JudgeLanguage.java

```java
package com.persimmon.pojjudge.judge;

public interface JudgeLanguage {
    String code();          // 与数据库 language 一致
    String image();         // 只能来自服务端配置
    String sourceName();    // 固定源码名，不接收用户传入的路径
    String artifactName();  // 准备阶段输出的文件名
    String compileScript(); // 成功时标准输出只能包含产物的原始字节
    String runScript();     // 从 /stdin.txt 读入，标准输出为答案

    // 只有直接启动本地机器码的策略需要额外的执行目录。
    default boolean needsExecDir() {
        return false;
    }
}
```

之所以叫 artifact，是因为产物不一定是 JAR，也不一定是原生程序。只要准备阶段能把产物以原始字节写到标准输出，宿主机就能按统一方式接收。脚本、路径、镜像全部由开发者维护，不能让提交者通过请求体指定 Docker 参数、任意镜像或拼接 Shell 指令。源码始终经文件传入。

### 2.2 新建 JavaLanguage.java

这两段脚本来自你的 DockerJavaJudge。保留原有主类 Main、UTF-8、关闭注解处理器和 JVM 参数。保留旧的 poj.judge.image 配置，原来的 POJ_JUDGE_IMAGE 环境变量也继续有效。

```java
package com.persimmon.pojjudge.judge;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class JavaLanguage implements JudgeLanguage {
    private final String image;

    public JavaLanguage(@Value("${poj.judge.image}") String image) {
        this.image = image;
    }

    @Override public String code() { return "JAVA"; }
    @Override public String image() { return image; }
    @Override public String sourceName() { return "Main.java"; }
    @Override public String artifactName() { return "program.jar"; }

    @Override
    public String compileScript() {
        return """
                mkdir /tmp/classes || exit 70
                /opt/java/openjdk/bin/javac -encoding UTF-8 -proc:none -d /tmp/classes /Main.java || exit 65
                test -f /tmp/classes/Main.class || exit 65
                /opt/java/openjdk/bin/jar --create --file /tmp/program.jar -C /tmp/classes . || exit 70
                exec /bin/cat /tmp/program.jar
                """;
    }

    @Override
    public String runScript() {
        return """
                exec /opt/java/openjdk/bin/java -Dfile.encoding=UTF-8 -XX:ActiveProcessorCount=1 -XX:-UsePerfData -Xms8m -cp /program.jar Main < /stdin.txt
                """;
    }
}
```

先读编译脚本。javac 把 class 写在容器的 /tmp/classes 下，jar 把主类及其内部类等文件打成一份包。最后 cat 将 JAR 的字节流写到 stdout，DockerRunner 通过 docker start --attach 捕获。容器删除后，Worker 仍持有 byte[]。这也解释了为何这里不能随便加一条 echo 编译成功。它会混入二进制产物。需要调试脚本时使用 stderr，且不要把用户源码或隐藏用例写进公共日志。

运行时 `< /stdin.txt` 把文件重定向到程序的标准输入。代码里的 Scanner、BufferedReader 都从同一条输入通道读数据。exec 让当前 shell 进程被真正的运行程序替换，容器的退出状态可以反映程序执行结果。

### 2.3 新建 LanguageRegistry.java

```java
package com.persimmon.pojjudge.judge;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
public class LanguageRegistry {
    private final Map<String, JudgeLanguage> strategies;

    public LanguageRegistry(List<JudgeLanguage> languages) {
        Map<String, JudgeLanguage> entries = new HashMap<>();
        for (JudgeLanguage language : languages) {
            if (entries.putIfAbsent(language.code(), language) != null) {
                throw new IllegalStateException("Duplicate language: " + language.code());
            }
        }
        if (!entries.containsKey("JAVA")) {
            throw new IllegalStateException("Missing JAVA strategy");
        }
        strategies = Map.copyOf(entries);
    }

    public JudgeLanguage find(String code) {
        return code == null ? null : strategies.get(code);
    }

    public List<String> images() {
        return strategies.values().stream()
                .map(JudgeLanguage::image).distinct().sorted().toList();
    }
}
```

你可能会好奇，这里没有任何地方写 `new JavaLanguage(...)`，List 中怎么就有对象了？

启动类在 com.persimmon.pojjudge 包下，Spring 扫描到子包中的 @Component，创建这些 Bean。创建 LanguageRegistry 时，构造器参数 List<JudgeLanguage> 让 Spring 收集实现该接口的 Bean。现在只有 JavaLanguage，后面再加两个类就会收到三个对象。参考 [Spring 的集合依赖注入](https://docs.spring.io/spring-framework/reference/core/beans/annotation-config/autowired.html)。

如果直接注入 Map<String, JudgeLanguage>，默认键来自 Bean 名，例如 javaLanguage，和数据库里的 JAVA 不同。这里按 code() 自己建表，用 putIfAbsent 阻止重复注册，再用 Map.copyOf 固定下来。策略只保存不可变配置，不把当前源码、题号、测试用例等请求数据放在成员变量里。这样第 13 篇的多个消费线程才能安全共享同一个 Bean。

## 三、让 DockerRunner 每次接收自己的镜像

只修改 `DockerRunner.java` 的以下四处。原来的 cli、readBounded、inspect、remove、removeOrphans、readOnlyMount 等保持原样。

### 3.1 删除全局镜像字段，替换构造器

从 `private final String image;` 上方“编译和运行共用的本地镜像引用”注释开始，到原构造器结束，换成下面的代码。workerLabel、CLI_LIMIT 和 STATE_FORMAT 等字段必须保留。

```java
    public DockerRunner(@Value("${poj.judge.worker-id}") String workerId) {
        if (!workerId.matches("[a-zA-Z0-9_-]{1,40}")) {
            throw new IllegalArgumentException("Invalid poj.judge.worker-id");
        }
        this.workerLabel = "com.persimmon.poj.judge=" + workerId;
    }
```

不建议增加 setImage()。假设线程 A 刚设置 Java 镜像，线程 B 又把共享字段改成 GCC，A 就可能把 javac 脚本发给错误的镜像。通过方法入参传入，每个调用使用各自线程栈上的值。

### 3.2 替换 run 方法签名

只替换从 public Result run 到开头左大括号的这两行，内部原来的 `create.addAll(List.of(image, "-c", script));` 保留，它现在引用方法参数。建议同步更新方法注释，说明 image 为受信任的镜像，execDir 表示是否需要原生程序执行目录。

```java
    public Result run(String image, List<String> mounts, String script, boolean execDir,
                      int memoryMb, Duration timeLimit, int outputLimit)
            throws IOException, InterruptedException {
```

### 3.3 给原生程序增加一个有界的临时目录

找到创建 create 列表后的 `for (String mount : mounts)`，在循环之前插入以下内容。原有 `/tmp:size=16m,mode=1777,noexec,nosuid,nodev` 保留。

```java
        // 默认 /tmp 仍然 noexec。只有 C++ 用例容器需要执行机器码。
        if (execDir) {
            create.addAll(List.of("--tmpfs",
                    "/poj-exec:rw,exec,nosuid,nodev,size=4m,mode=1777"));
        }
```

这一段在 Java 阶段不会启用。先记住两个细节。

1. **能读一个文件和能直接执行一个文件是两件事。** JVM 读取 JAR，Python 解释器读取 pyc，都由镜像里已有的程序执行。C++ 运行阶段需要 Linux 直接加载一份新的 ELF 文件。即使 chmod 增加执行位，在 noexec 的挂载点上也不能直接执行。
2. Windows 上 Files.write 保存的原始字节并不携带编译容器内原来的 Linux 权限位。宿主机绑定挂载还是只读的，不能指望在 /program.bin 上直接 chmod。我们在 C++ 用例容器中把它复制到独立 tmpfs，再设置权限。4 MiB 是挂载容量，原有 1 MiB 产物捕获上限仍然生效。

tmpfs 的 exec 允许从该目录执行程序。这里增加了一个可写且可执行的位置，只给 C++ 的运行阶段使用，不能把它当成完整安全边界。保留 --network none、非 root 用户、只读根文件系统、--cap-drop ALL、no-new-privileges、进程和内存上限等原有设置。不要使用 --privileged，不要挂载整个宿主机工作区或 Docker socket。当前方案用于本机受控学习，公开接受陌生人代码前仍需要独立安全评估。参见 [Docker tmpfs 挂载参数](https://docs.docker.com/engine/storage/tmpfs/) 与 [Docker 容器运行选项](https://docs.docker.com/engine/containers/run/)。

### 3.4 把 DockerRunner.checkImage() 换成 checkImages

```java
    public void checkImages(List<String> images) throws IOException, InterruptedException {
        List<String> args = new ArrayList<>(List.of("image", "inspect", "--format", "{{.Id}}"));
        args.addAll(images);
        control(args, "image inspect " + images);
    }
```

原来一次只检查 Java 镜像。现在把所有镜像名放在同一次 docker image inspect 后面。Worker 领取之前只拿到提交 ID，不能提前知道语言。当前所有消费者共享同一条队列，所以本章选择每个 Worker 都配齐全部镜像。一个镜像缺失会让该 Worker 停止正常领取，包括 Java 任务。这是为了避免先领取再发现没有编译器。将来做异构 Worker 时再考虑按语言路由和按能力补领。

## 四、把 DockerJavaJudge 改造成通用 DockerJudge

### 4.1 重命名并保留原有生命周期

在 IDEA 中选中 DockerJavaJudge 类名，按 Shift+F6，重命名为 `DockerJudge`，同时修改文件名。不要复制一份后保留原来的 @Component，否则两个 Bean 会争用同一个 Worker 文件锁。手工操作时也要把 JudgeWorker 中字段和构造器参数的 DockerJavaJudge 都改成 DockerJudge。

按以下顺序编辑重命名后的文件。

1. 保留 COMPILE_OUTPUT_LIMIT 和 RUN_OUTPUT_LIMIT。删除它们下方原来的 COMPILE、RUN 两个脚本及对应注释，它们已经搬进 JavaLanguage。
2. 保留 docker、workRoot、workerId、fake、lockChannel、workerLock 字段。用下面一段替换原构造器，第一行是新增字段。

```java
    private final LanguageRegistry languages;

    public DockerJudge(DockerRunner docker, LanguageRegistry languages,
                       @Value("${poj.judge.work-root}") String workRoot,
                       @Value("${poj.judge.worker-id}") String workerId,
                       @Value("${poj.judge.fake:false}") boolean fake) {
        this.docker = docker;
        this.languages = languages;
        this.workRoot = Path.of(workRoot).toAbsolutePath().normalize();
        this.workerId = workerId;
        this.fake = fake;
    }
```

3. 文件中有两处 `docker.checkImage();`，一处在 initialize 的 !fake 分支，一处在对外公开的 checkImage 方法内部。两处都换成下面这行。

```java
docker.checkImages(languages.images());
```

4. **保留 DockerJudge 对外的 checkImage() 方法名**，因此 JudgeWorker 里的 judge.checkImage() 无需改名。初始化仍先获取本机文件锁，只有启动阶段执行 removeOrphans。不要把清理同一 Worker 的所有容器放进 evaluate，否则会误删另一条消费线程正在运行的容器。
5. 原类注释中的“评测一份 Java 提交”可以改成“按语言策略评测一份提交”。下面的 check、normalize、close 都不改。

### 4.2 替换整个 evaluate 方法

```java
    public JudgeVerdict evaluate(JudgeTask task) throws IOException, InterruptedException {
        JudgeLanguage language = languages.find(task.language());
        if (language == null || task.testCases() == null || task.testCases().isEmpty()) {
            return JudgeVerdict.SYSTEM_ERROR;
        }

        Files.createDirectories(workRoot);
        Path work = Files.createTempDirectory(workRoot, "submission-");
        Path source = work.resolve(language.sourceName());
        Path program = work.resolve(language.artifactName());
        Path input = work.resolve("stdin.txt");

        try {
            Files.writeString(source, task.sourceCode(), StandardCharsets.UTF_8);
            DockerRunner.Result compiled = docker.run(
                    language.image(),
                    List.of(DockerRunner.readOnlyMount(source, "/" + language.sourceName())),
                    language.compileScript(), false,
                    512, Duration.ofSeconds(20), COMPILE_OUTPUT_LIMIT);

            // 延续当前 POJ 的判定策略。准备阶段资源超限也算 CE。
            if (compiled.timedOut() || compiled.overflow() || compiled.oomKilled()
                    || compiled.exitCode() == 65) {
                return JudgeVerdict.CE;
            }
            if (compiled.exitCode() != 0 || compiled.stdout().length == 0) {
                return JudgeVerdict.SYSTEM_ERROR;
            }
            // 原样保存二进制，不能先转 String 再转回字节。
            Files.write(program, compiled.stdout());

            for (JudgeTask.TestCase testCase : task.testCases()) {
                Files.writeString(input, testCase.input(), StandardCharsets.UTF_8);
                DockerRunner.Result run = docker.run(
                        language.image(),
                        List.of(DockerRunner.readOnlyMount(program, "/" + language.artifactName()),
                                DockerRunner.readOnlyMount(input, "/stdin.txt")),
                        language.runScript(), language.needsExecDir(),
                        task.memoryLimitMb(), Duration.ofMillis(task.timeLimitMs()),
                        RUN_OUTPUT_LIMIT);
                JudgeVerdict verdict = check(run, testCase.expectedOutput());
                if (verdict != JudgeVerdict.AC) {
                    return verdict;
                }
            }
            return JudgeVerdict.AC;
        } finally {
            Files.deleteIfExists(input);
            Files.deleteIfExists(program);
            Files.deleteIfExists(source);
            Files.deleteIfExists(work);
        }
    }
```

重点理解 compileScript 和 runScript 两次调用的区别。准备阶段固定传 false，编译器只生成文件，使用原来不可直接执行的 /tmp 即可。运行阶段才查询 needsExecDir。源码文件、产物文件和 stdin.txt 都位于这一份提交的独立目录。每个用例沿用原来的一个新容器，预期答案始终在 Worker 内比较，没有挂载给用户程序。

| 阶段 | 条件 | 处理 |
| --- | --- | --- |
| 选择策略 | 未注册语言、无用例 | SYSTEM_ERROR，避免偷偷用 Java 运行 |
| 准备 | 退出码 65、超时、输出溢出或 OOM | 沿用旧逻辑，CE |
| 准备 | 其他非零退出码或空产物 | SYSTEM_ERROR |
| 用例运行 | 输出超限、超时、OOM 或非零退出 | 沿用 check 的优先级，分别为 OLE、TLE、RE |
| 正常退出 | 严格 UTF-8 解码，保留原有换行处理 | 与答案相符 AC，否则 WA |

65、70 是本项目固定脚本使用的约定，不是所有编译器天然返回的错误码。运行阶段用户程序也能返回 65 或 70，所以不能把运行时的 65 一律判成 CE，或把运行时的 70 一律判成系统故障。当前 check 会归为 RE。后续若要细分沙箱准备错误与用户程序异常，需要独立的可信状态通道。

### 4.3 在还只有 Java 时停下来验收

```powershell
Set-Location E:\Projects\POJ\POJbackend
docker image inspect --format '{{.Id}}' eclipse-temurin:21-jdk-jammy
mvn -pl poj-judge -DskipTests compile
```

确认本机已有原 Java 镜像。若你设置了 POJ_JUDGE_IMAGE，就检查自己的实际镜像。启动原有基础设施、Eureka、Core、Gateway 和 Vue。在另一个后端根目录窗口运行以下命令。确保 fake 关闭。

```powershell
$env:POJ_JUDGE_FAKE = 'false'
mvn -pl poj-judge spring-boot:run
```

用以前已通过的 Java 答案提交一次，应仍然 AC。再试一个明显的语法错误，例如 `public class Main { int x = ; }`，应得到 CE。若两份都 AC，先确认没有其他 fake Worker 抢到了任务。通过这一检查再停止 Judge，进入第二阶段。此时 Core 和前端都还没有放开其他语言。

## 五、第二阶段，新增 C++ 和 Python

### 5.1 准备镜像和配置

在 Docker Desktop 使用 Linux 容器。原 DockerRunner 构造命令带 --pull never，缺少镜像时不会自动下载。第一次下载 GCC 镜像可能花费较长时间，确认磁盘空间够用。每台运行 Judge 的 Docker 引擎都需要准备镜像。

```powershell
docker pull gcc:14-trixie
docker pull python:3.12-slim-bookworm
docker image inspect --format '{{.Id}}' eclipse-temurin:21-jdk-jammy gcc:14-trixie python:3.12-slim-bookworm
docker run --rm --network none --user 10001:10001 gcc:14-trixie g++ --version
docker run --rm --network none --user 10001:10001 python:3.12-slim-bookworm python3 --version
```

这里只运行镜像自带的版本命令。镜像标签选自 [Docker 官方 GCC 镜像清单](https://github.com/docker-library/official-images/blob/master/library/gcc) 和 [Docker 官方 Python 镜像清单](https://github.com/docker-library/official-images/blob/master/library/python)。14 指 GCC 工具链版本，C++17 由稍后的 -std=c++17 决定。标签可能随补丁更新，多个 Worker 应使用相同版本。更严格的可复现实验可以在验证后固定相同镜像摘要。

打开 `POJbackend/poj-judge/src/main/resources/application.yml`，把 poj.judge 下原来的 image 一行换成下面三行，保留其余配置，不要再创建第二个 poj 节点。

```yaml
    image: ${POJ_JUDGE_IMAGE:eclipse-temurin:21-jdk-jammy}
    cpp-image: ${POJ_JUDGE_CPP_IMAGE:gcc:14-trixie}
    python-image: ${POJ_JUDGE_PYTHON_IMAGE:python:3.12-slim-bookworm}
```

### 5.2 新建 CppLanguage.java

```java
package com.persimmon.pojjudge.judge;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class CppLanguage implements JudgeLanguage {
    private final String image;

    public CppLanguage(@Value("${poj.judge.cpp-image}") String image) {
        this.image = image;
    }

    @Override public String code() { return "CPP"; }
    @Override public String image() { return image; }
    @Override public String sourceName() { return "main.cpp"; }
    @Override public String artifactName() { return "program.bin"; }
    @Override public boolean needsExecDir() { return true; }

    @Override
    public String compileScript() {
        return """
                command -v g++ >/dev/null || exit 70
                g++ -std=c++17 -O2 -pipe /main.cpp -o /tmp/program.bin || exit 65
                test -s /tmp/program.bin || exit 70
                exec /bin/cat /tmp/program.bin
                """;
    }

    @Override
    public String runScript() {
        return """
                cp /program.bin /poj-exec/main || exit 70
                chmod 500 /poj-exec/main || exit 70
                exec /poj-exec/main < /stdin.txt
                """;
    }
}
```

**准备阶段发生了什么？** g++ 驱动预处理、编译、汇编和链接。-std=c++17 选择标准，-O2 开启优化，-pipe 让编译过程中的部分步骤通过管道传递数据，-o 指定输出文件。这里没有使用 -static，运行时可能需要动态加载器、libstdc++ 等库。当前准备和运行共用同一镜像，降低不同系统库版本带来的兼容性问题。参考 [GCC 的语言标准选项](https://gcc.gnu.org/onlinedocs/gcc/C-Dialect-Options.html)。

**为什么同一份字节在 Windows 上也能保存？** 宿主机只是收发字节，不负责执行 Linux ELF。编译容器生成 /tmp/program.bin，Worker 用 Files.write 存到本机临时目录。每个运行容器都只读挂载它为 /program.bin，随后复制到自己的 /poj-exec/main。chmod 500 让文件所有者可读可执行。程序运行结束，这个容器的 tmpfs 随之消失，下一个用例再次从原始只读文件开始。

如果你以后要缩小运行镜像，必须验证目标 CPU 架构、动态加载器和共享库兼容性。当前学习版本使用完整 GCC 镜像，体积和可用工具都更多，不能据此视为生产级沙箱。

### 5.3 新建 PythonLanguage.java

```java
package com.persimmon.pojjudge.judge;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class PythonLanguage implements JudgeLanguage {
    private final String image;

    public PythonLanguage(@Value("${poj.judge.python-image}") String image) {
        this.image = image;
    }

    @Override public String code() { return "PYTHON"; }
    @Override public String image() { return image; }
    @Override public String sourceName() { return "main.py"; }
    @Override public String artifactName() { return "program.pyc"; }

    @Override
    public String compileScript() {
        return """
                command -v python3 >/dev/null || exit 70
                python3 -I -B -c 'import py_compile,sys; py_compile.compile(sys.argv[1], cfile=sys.argv[2], doraise=True)' /main.py /tmp/program.pyc || exit 65
                test -s /tmp/program.pyc || exit 70
                exec /bin/cat /tmp/program.pyc
                """;
    }

    @Override
    public String runScript() {
        return """
                exec python3 -I -B -X utf8 /program.pyc < /stdin.txt
                """;
    }
}
```

“Python 是解释型语言，为什么也有编译步骤？” CPython 运行源码时会将它编译成字节码，再由解释器执行。这里显式调用 py_compile，有两个很实际的好处。

- 语法错误和缩进错误在准备阶段就能按 CE 返回。运行时的除零、找不到模块等异常仍归为 RE。
- 生成的 pyc 能复用“准备一次 → 传回字节 → 每个用例启动新容器”的流程。编译阶段不会运行用户的顶层语句。执行用例时仍会启动 Python 解释器。

按命令顺序拆开：

| 片段 | 作用 |
| --- | --- |
| python3 -c | 执行我们写死的准备脚本，源码文件路径作为参数传入 |
| sys.argv[1] 和 sys.argv[2] | 分别为 /main.py 与 /tmp/program.pyc |
| cfile 与 doraise=True | 把产物写到可写的临时目录，失败时抛异常让进程非零退出 |
| -I | 使用 Python 隔离模式，减少用户环境与脚本路径对模块搜索的影响 |
| -B | 不自动为导入模块写 pyc 缓存，仍允许显式调用 py_compile 生成目标文件 |
| -X utf8 | 运行时使用 UTF-8 模式 |

pyc 与解释器版本有关，不能在不同版本间随意混用。两阶段用同一个 Python 镜像。当前只提供单文件程序和镜像内已有的模块，不在判题时联网 pip install。-I 本身不提供安全沙箱，隔离仍由 Docker 配置负责。参考 [Python py_compile](https://docs.python.org/3.12/library/py_compile.html) 和 [Python 命令行参数](https://docs.python.org/3.12/using/cmdline.html)。

### 5.4 验证策略真的独立

此时不需要回到 evaluate 写 if CPP 或 else if PYTHON。新类被 Spring 扫描后，注册表中已有三份策略。可以在 IDEA 给 LanguageRegistry 构造器末尾打断点，查看 entries.keySet()。若只有 JAVA，优先检查两个新文件的包名、@Component 和启动的模块。

注意“添加语言只改策略”的适用范围。Judge 的判题流程不用改，但协议白名单、镜像供应和前端选项仍需同步。某种语言将来如果要多文件工程、交互式评测或特殊判题器，就要重新设计产物和输入输出协议。

## 六、用一份独立的小测试检查真实沙箱

这一步推荐在放开 Core 前做。新建测试文件，注意目录是 **src/test/java**。

`POJbackend/poj-judge/src/test/java/com/persimmon/pojjudge/judge/MultiLanguageSmoke.java`

```java
package com.persimmon.pojjudge.judge;

import com.persimmon.pojjudge.dto.JudgeTask;
import java.util.List;
import java.util.UUID;

// 在 IDEA 点 main 运行。只用本文件中的固定测试数据，不连 Core、数据库或队列。
public class MultiLanguageSmoke {
    public static void main(String[] args) throws Exception {
        String worker = "local-smoke";
        LanguageRegistry registry = new LanguageRegistry(List.of(
                new JavaLanguage("eclipse-temurin:21-jdk-jammy"),
                new CppLanguage("gcc:14-trixie"),
                new PythonLanguage("python:3.12-slim-bookworm")));
        DockerJudge judge = new DockerJudge(new DockerRunner(worker), registry,
                "./target/language-smoke", worker, false);
        // 手动 new 的对象不会由 Spring 执行生命周期回调。
        judge.initialize();
        try {
            verify(judge, "JAVA", """
                    import java.util.Scanner;
                    public class Main {
                        public static void main(String[] args) {
                            Scanner in = new Scanner(System.in);
                            System.out.println(in.nextLong() + in.nextLong());
                        }
                    }
                    """, JudgeVerdict.AC);
            verify(judge, "CPP", """
                    #include <iostream>
                    int main() {
                        long long a, b;
                        std::cin >> a >> b;
                        std::cout << a + b << std::endl;
                        return 0;
                    }
                    """, JudgeVerdict.AC);
            verify(judge, "PYTHON", """
                    a, b = map(int, input().split())
                    print(a + b)
                    """, JudgeVerdict.AC);
            verify(judge, "PYTHON", "if True print(1)", JudgeVerdict.CE);
        } finally {
            judge.close();
        }
    }

    private static void verify(DockerJudge judge, String language, String source,
                               JudgeVerdict expected) throws Exception {
        JudgeTask task = new JudgeTask("1", UUID.randomUUID(), "1", language, source,
                3000, 256, List.of(
                        new JudgeTask.TestCase(1, "1 2\n", "3\n"),
                        new JudgeTask.TestCase(2, "-5 2\n", "-3\n")));
        JudgeVerdict actual = judge.evaluate(task);
        System.out.println(language + " expected=" + expected + " actual=" + actual);
        if (actual != expected) {
            throw new AssertionError("Unexpected verdict for " + language);
        }
    }
}
```

在 IDEA 使用 JDK 21，工作目录可设为 poj-judge，点击 main 左侧运行按钮。先确保 Docker Desktop 正常，且没有其他 Worker 使用 local-smoke 这个 ID，初始化会清理该 ID 以前的孤儿容器。若你修改过镜像标签，测试构造器中的名字同步替换。这里没有启动 Spring，@Value 不会替你读配置。

```powershell
Set-Location E:\Projects\POJ\POJbackend
mvn -pl poj-judge test-compile
```

test-compile 只检查代码能否编译。**还要在 IDEA 运行 main 才会实际启动容器。** 正常预期如下。

```text
JAVA expected=AC actual=AC
CPP expected=AC actual=AC
PYTHON expected=AC actual=AC
PYTHON expected=CE actual=CE
```

前三份代码各有两个用例，最后一份在准备阶段退出，所以正常是 3 × (1 + 2) + 1 = 10 个短生命周期容器。这个测试不消耗第 17 篇用户的提交额度，不走数据库、RabbitMQ 或 SSE，方便定位容器层的问题。它也不验证 Spring 是否发现新策略，完整链路还需要第九节。

## 七、第三阶段，先升级所有 Judge，再开放 Core

先确认没有旧版 Judge 仍在消费，部署的每个 Worker 都有三个镜像和三个策略。保留原来的 worker-id、parallelism、手动 ACK、租约和结果重试。不要为了接入 C++ 新建一组与旧版 Java Worker 竞争同一队列的“C++ 专用 Worker”。

在 `POJbackend/poj-core/src/main/java/com/persimmon/pojbackend/dto/CreateSubmissionRequest.java` 完整替换为以下内容。

```java
package com.persimmon.pojbackend.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record CreateSubmissionRequest(
        @NotBlank
        @Pattern(regexp = "JAVA|CPP|PYTHON", message = "仅支持 JAVA、CPP、PYTHON")
        String language,

        @NotBlank @Size(max = 20000)
        String sourceCode) {}
```

这里用 @Pattern 的整串匹配，大小写严格区分。发送 CPP 有效，发送 C++、cpp、PY、PYTHON3 均应得到 400。@NotBlank 会拒绝空值。源码仍限制为 20000 个 Java 字符串长度单位，与页面现有长度限制一致。

用户只能提交语言代码和源码。即使前端阻止用户选择别的值，服务端也必须验证。Judge 再检查一次未知语言，是为了处理旧任务或配置不一致。已入库却没有策略的任务属于系统问题，不能把它算成用户编译错误。若后端有多个 Core，必须全部更新才能放开前端，否则相同请求可能在某个实例获得 201，在另一个实例获得 400。

## 八、前端增加语言选择器，并且切换语言不覆盖草稿

本次只需要改题目详情页的编辑区。无需接入 Monaco Editor，也不必改 SSE、排行榜或者提交记录接口。

### 8.1 先清理一个影响构建的旧常量

你的 `POJfrontend/src/views/SubmissionDetailView.vue` 已经切换到 SSE，但第 11 行附近还剩一行 `const POLL_DELAY_MS = 1500`。确认它没有调用后删除这一行。项目开启了 noUnusedLocals，Vite 开发页面能打开，运行 npm run build 的 vue-tsc 仍会报 TS6133。不要删除新的 SSE 重连逻辑。

### 8.2 修改 src/views/ProblemDetailView.vue 的状态

从文件顶部的 `const STARTER_CODE =` 开始替换到旧 Java 模板反引号结束，保留后面的 `const MAX_SOURCE_LENGTH = 20_000`。原文件已经导入 computed 和 ref，不需要额外导包。

```ts
type Language = 'JAVA' | 'CPP' | 'PYTHON'

const labels: Record<Language, string> = {
  JAVA: 'Java 21',
  CPP: 'C++17',
  PYTHON: 'Python 3.12',
}

function newDrafts(): Record<Language, string> {
  return {
    JAVA: `public class Main {
    public static void main(String[] args) {
    }
}
`,
    CPP: `#include <iostream>

int main() {
    return 0;
}
`,
    PYTHON: `# 从标准输入读取，向标准输出写入
`,
  }
}

const language = ref<Language>('JAVA')
const drafts = ref(newDrafts())

// v-model 对可写计算属性赋值时会调用 set，只改当前语言的草稿。
const sourceCode = computed({
  get: () => drafts.value[language.value],
  set: (value: string) => { drafts.value[language.value] = value },
})
```

**同时删除下方原来的 `const sourceCode = ref(STARTER_CODE)`**。现在 sourceCode 由可写 computed 提供。编辑器读它时，get 根据当前语言选择草稿；输入字符时，set 只更新当前语言的字符串。切到 Python 再切回 Java，原 Java 草稿仍在。newDrafts 每次都生成新对象，避免把已经修改的草稿当成初始模板。

在监听 problemId 和 retryCount 的原 watch 中，找到 `sourceCode.value = STARTER_CODE`，替换为两行。

```ts
        language.value = 'JAVA'
        drafts.value = newDrafts()
```

这是当前页面的内存草稿。切换题目、重新加载题目、刷新浏览器或提交成功跳走后都会重置。第 19 篇只持久化登录，没有自动保存用户源码。本章也不会把源码写入浏览器持久化存储。

### 8.3 修改 submit 函数的两处内容

先把验证失败的文案改为 `请输入代码，长度不能超过 20,000。`，保留原来的 trim 和长度判断。然后将原来的 `language: 'JAVA'` 那一整行请求体替换如下。

```ts
                body: JSON.stringify({ language: language.value, sourceCode: sourceCode.value }),
```

原有 JWT、AbortController、提交按钮防重复、成功后跳转 submission-detail 的逻辑都保留。此处传输的是选项的 code，不能传 labels[language.value]。

### 8.4 修改 template

把 `<h2 id="submit-title">提交 Java 代码</h2>` 改成 `<h2 id="submit-title">提交代码</h2>`。找到 `<form class="code-form" @submit.prevent="submit">`，在它里面、“源代码”标签之前插入以下内容。

```vue
                    <label for="language">编程语言</label>
                    <select id="language" v-model="language" :disabled="submitting"
                            @change="submitError = ''">
                        <option v-for="(label, code) in labels" :key="code" :value="code">
                            {{ label }}
                        </option>
                    </select>
```

下面原有的 textarea 继续使用 v-model="sourceCode"。Vue 模板会自动解包 ref，脚本中仍使用 .value。选择器和编辑器共用 submitting，避免请求发出后又切换语言造成误解。

可选，在 src/style.css 末尾加上以下样式，与项目已有绿色按钮和输入框保持一致。

```css
.code-form select {
  width: 100%;
  min-width: 0;
  font: inherit;
  color: inherit;
  background: white;
  border: 1px solid #9cac9f;
  border-radius: 8px;
  padding: 0.55rem 0.7rem;
}
```

## 九、真实提交与 SSE 联调

### 9.1 编译和启动

从后端根目录打包。当前项目是多模块 Maven，既要编译 Judge，也要编译 Core 的 DTO。

```powershell
Set-Location E:\Projects\POJ\POJbackend
mvn -pl poj-core,poj-judge -DskipTests package
```

正常启动 MySQL、Redis、RabbitMQ、Eureka、Gateway。确认第 20 篇用于定向 SSE 的环境变量和跳过发布开关都已恢复。旧 Core 和旧 Judge 停止后，分别在两个窗口启动更新后的实例。若希望先确保 Worker 就绪，可以先启动 Judge，等 Core 启动并完成注册后再让前端提交。Core 暂时不可用期间 Judge 可能打印服务发现重试日志。

```powershell
Set-Location E:\Projects\POJ\POJbackend
$env:POJ_JUDGE_FAKE = 'false'
mvn -pl poj-judge spring-boot:run
```

```powershell
Set-Location E:\Projects\POJ\POJbackend
mvn -pl poj-core spring-boot:run
```

最后启动前端。

```powershell
Set-Location E:\Projects\POJ\POJfrontend
npm run build
npm run dev
```

### 9.2 用同一道 A+B 题提交三种答案

使用本地测试账号。选择题意为“一行两个整数，输出它们的和”的已发布题，最好有负数用例。若没有，可以用管理员页面创建一题，样例输入 `1 2`、输出 `3`，隐藏输入 `-5 2`、输出 `-3`，设置 3000ms、256 MiB 作为首轮实验值并发布。统计“通过题数增加 1”时，选当前测试账号此前没通过的题。

打开浏览器开发者工具 Network。先在 Java 模板中加一行注释，切到 C++，再切回 Java，确认注释仍在。然后分别用以下三份源码提交，每次成功后从提交详情页的“返回题目”回去，重新选择语言。不要复制测试类中 verify 的外壳。

**Java 21**

```java
import java.util.Scanner;

public class Main {
    public static void main(String[] args) {
        Scanner in = new Scanner(System.in);
        System.out.println(in.nextLong() + in.nextLong());
    }
}
```

**C++17**

```cpp
#include <iostream>

int main() {
    long long a, b;
    std::cin >> a >> b;
    std::cout << a + b << std::endl;
    return 0;
}
```

**Python 3.12**

```python
a, b = map(int, input().split())
print(a + b)
```

检查四个层次。

1. 每次 POST /api/problems/{id}/submissions 的请求体分别带 JAVA、CPP、PYTHON。正常返回 201，三个 id 各不相同。
2. 提交详情里语言与源码一致。若初次 GET 返回 PENDING 或 RUNNING，会建立 /api/submissions/{id}/events，收到终态后停止。若初次 GET 已经读到 AC，不建流也正常。
3. 在 MySQL 查询刚才的三份提交。将 SQL 中示例编号换成实际提交 ID。不要把判题用例或其他用户源码打印到日志。

```sql
USE poj;
SELECT id, user_id, problem_id, language, status,
       judge_started_at, judge_finished_at
FROM submission
WHERE id IN (101, 102, 103)
ORDER BY id;
```

4. 三份都通过后，查看第 19 篇排行榜。原榜单最多还可能使用约 30 秒的旧快照。对同一个用户，同一道题首次通过才加 1，换语言重复 AC 不额外加分。不要为每种语言创建一套排行榜。

### 9.3 选择几个反例定位问题

第 17 篇限制同一用户连续 10 秒最多 3 次、60 秒最多 15 次。三种语言共享额度。如果收到 429，等待 Retry-After 再试，不要为实验关闭限流。

| 实验 | 修改 | 预期 | 检查的代码 |
| --- | --- | --- | --- |
| C++ 编译失败 | 把 main 中的 return 0; 改成 return 0，保留右大括号 | CE | g++ 非零退出映射为 65 |
| Python 语法错误 | 提交 `if True print(1)` | CE | py_compile 在准备阶段失败 |
| Python 运行错误 | 提交 `print(1 / 0)` | RE | 语法有效，执行时抛异常 |
| C++ 答案错误 | 将加法改为减法，输入仍包含 1 2 | WA | 共享的 check 与 normalize |
| 非法协议值 | 测试客户端发送 language 为 RUBY | 400 | DTO 先拒绝，不创建判题任务 |

最后一项可在已经登录的本地前端用浏览器的 Network 面板查看之前的 POST 格式，也可直接运行下面的 PowerShell。只有输入自己本地测试账号和题号即可。这里不把 JWT 放在命令行参数中，也不依赖 PowerShell 7 的 SkipHttpErrorCheck。

```powershell
$base = 'http://127.0.0.1:8088'
$problemId = [long](Read-Host '输入本地已发布的测试题编号')
$cred = Get-Credential -Message '输入本地 POJ 测试账号'
try {
    $ct = 'application/json; charset=utf-8'
    $body = @{ username = $cred.UserName; password = $cred.GetNetworkCredential().Password } | ConvertTo-Json -Compress
    $login = Invoke-RestMethod -Method Post -Uri "$base/api/auth/login" -ContentType $ct -Body ([Text.Encoding]::UTF8.GetBytes($body)) -ErrorAction Stop
    if (-not $login.accessToken) { throw '登录响应缺少 accessToken' }
    $headers = @{ Authorization = "Bearer $($login.accessToken)" }
    $invalid = @{ language = 'RUBY'; sourceCode = 'puts 3' } | ConvertTo-Json -Compress
    try {
        $null = Invoke-RestMethod -Method Post -Uri "$base/api/problems/$problemId/submissions" -Headers $headers -ContentType $ct -Body ([Text.Encoding]::UTF8.GetBytes($invalid)) -ErrorAction Stop
        throw '非法语言被接受，请检查所有 Core 实例是否已更新'
    } catch {
        if (-not $_.Exception.Response -or [int]$_.Exception.Response.StatusCode -ne 400) { throw }
        Write-Output 'HTTP 400，语言白名单生效'
    }
} finally {
    Remove-Variable cred, body, login, headers -ErrorAction SilentlyContinue
}
```

## 十、几个容易忽略的工程问题

### 10.1 不同语言使用相同时间和内存限制公平吗？

当前判题使用 Docker inspect 的 StartedAt 与 FinishedAt 之差，包含入口脚本和运行时启动开销。C++ 还包含复制与设置权限的时间，Java 有 JVM 启动开销，Python 需要启动解释器。数据库里的 judge_started_at 到 judge_finished_at 则覆盖编译、全部用例及大量管理操作，两者不能直接对比。

本章保持所有语言使用题目原有的 timeLimitMs 和 memoryLimitMb，不随意给某种语言乘固定倍数。这样便于验证重构没有改变原始规则，但不能推导出竞赛意义上的公平性。低内存下 JVM 可能还没执行 main 就启动失败。后续可以用相同算法和代表性输入，单独记录每种语言的容器耗时和内存，再决定是否配置语言系数、基础启动预算或不同题面限制。

### 10.2 为什么要先有准备阶段，再逐个用例运行？

准备阶段 512 MiB、20 秒、每条输出流 1 MiB。运行阶段用题目限制，单条输出流仍为 128 KiB。它们是两套独立预算。1 MiB 限制覆盖产物本身，较大的 C++ 可执行文件或庞大的模板诊断可能被判为 CE。/tmp 还受 16 MiB 限制。遇到问题先验证最小程序，不要一上来取消所有限制。以后如果想区分准备超时、编译器异常和产物过大，需要先完善内部诊断，再考虑向用户展示经过处理的错误摘要。

### 10.3 排查顺序

| 现象 | 先查什么 |
| --- | --- |
| Judge 启动时 image inspect 失败 | 确认使用 Linux 容器，核对三个标签以及 Worker 进程读取的环境变量。缺任何一个都会失败 |
| 新语言提交直接 400 | 查看 Network 中的 language 是 CPP、PYTHON 还是用户界面文本，检查全部 Core 的 DTO |
| Java 正常，新语言全是 SYSTEM_ERROR | 检查是否混入旧 Worker、策略有没有 @Component、注册表是否找到代码、实际镜像内是否有 g++ 或 python3 |
| C++ 编译成功但最小程序也是 RE | 检查是否只读挂载了 /program.bin，运行阶段 needsExecDir 是否为 true，/poj-exec 是否允许执行，复制和 chmod 是否成功 |
| Python 全部 CE | 核对 main.py 和 /tmp/program.pyc 的文件名、-c 脚本引号及 cfile 参数，检查文本块内单引号是否被替换为中文标点 |
| Python 运行 RE | 先用最小的 print(3) 区分输入处理异常与解释器启动问题，确认编译、运行使用同一镜像 |
| 返回 201 后长期 PENDING | 看 Judge 是否成功启动、Eureka 是否能发现 Core、领取前镜像检查和 RabbitMQ 重试日志 |
| 编译错误的程序也返回 AC | 核对 POJ_JUDGE_FAKE 和是否仍有其他模拟 Worker 正在消费 |
| mvn 测试编译找不到 DockerJavaJudge | 搜索旧类名的引用，确认重命名时更新了 JudgeWorker 和本地自建测试 |
| 页面开发环境正常但 npm run build 报 TS6133 | 检查第八节的旧 POLL_DELAY_MS、STARTER_CODE 和重复声明的 sourceCode |

DockerRunner 的 Result 目前没有返回 stderr 正文，所以不能指望在页面看到编译器报错。如果需要检查某个固定脚本，优先在隔离的本机测试入口使用自写的最小示例和 IDEA 断点观察 exitCode、overflow、timedOut、oomKilled、stdout.length。不要为排查一次问题把用户程序直接放在宿主机执行。

## 十一、如何判断这次重构真的有用？

假设下一次加入 Go，先回答几个问题。它如何把源码变成单一产物？镜像是否需要预装依赖？构建缓存放在哪里？运行时是否需要额外执行目录？是否能在禁网和只读根文件系统下完成准备？

如果这些问题可以在新的 JudgeLanguage 实现和受信任的镜像配置中回答，就不需要再改任务领取、消息确认、SSE、判题主循环和答案比较。Core 负责声明允许用户提交哪些语言，前端负责提供对应选项。**能清楚说出新增语言要改哪些地方、为什么其他地方可以保持不动，就是这一章设计模式的学习目标。**
