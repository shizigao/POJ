# POJ Java 判题教程

本篇接在 [分页查询和代码提交](./分页查询和代码提交.md) 后面。先用固定结果验证任务流转，再接上 Docker。每份提交只编译一次，每个测试用例用一个新的 Linux 运行容器。提交和详情接口继续沿用上一章，详情里的 `status` 会显示最新结果。

流程是 `PENDING → RUNNING → 判题结果`。单个 Worker 轮询 MySQL，按 ID 领取任务，编译源码，再按 `case_no` 依次运行样例和隐藏用例。首个用例失败即写回结果。标准答案留在 Worker 内存中，运行容器的标准输入每次只收到当前用例。

| 状态 | 含义 |
| --- | --- |
| `PENDING` / `RUNNING` | 等待领取 / 正在判题 |
| `AC` / `WA` | 通过全部用例 / 输出不符 |
| `CE` / `RE` | 编译失败 / 程序异常退出 |
| `TLE` / `OLE` | 运行超时 / 超出输出上限 |
| `SYSTEM_ERROR` | Docker、题目数据或 Worker 出现故障 |

本版将容器内存超限归入 `RE`，以后需要时可增加 `MLE`。示例面向你的本机开发环境，Worker 和执行容器使用本机的 Linux Docker 引擎。编译及执行容器都使用非 root 用户、禁网、只读根目录和有大小上限的临时目录，限制 CPU、内存与进程数。Docker 控制接口、数据库凭据、JWT 密钥和项目目录都留在容器外。对外开放给陌生用户前，应把执行环境部署到隔离的专用主机或虚拟机。 [Docker 运行参数](https://docs.docker.com/reference/cli/docker/container/run/) · [Docker 引擎安全](https://docs.docker.com/engine/security/)

## 1. 给提交表加判题字段

在 `POJbackend/sql` 新建 `v4_judge.sql`。在执行过 [v3_submission.sql](../../sql/v3_submission.sql) 的数据库中运行一次，再用 `SHOW CREATE TABLE poj.submission;` 检查。

```sql
USE poj;

ALTER TABLE submission
    ADD COLUMN judge_started_at DATETIME(3) NULL,
    ADD COLUMN judge_finished_at DATETIME(3) NULL,
    ADD KEY idx_submission_status_id (status, id),
    ADD KEY idx_submission_status_started_at (status, judge_started_at);
```

现有提交保持原状态。新建提交继续写 `PENDING`。时间全由 MySQL 写入，避免 Worker 与数据库时钟不一致影响遗留任务判断。两个字段由判题 SQL 直接管理，只显示状态的第一版无需改 `Submission` 或 VO。 [MySQL 日期时间函数](https://dev.mysql.com/doc/refman/8.0/en/date-and-time-functions.html)

## 2. 领取任务和写回结果

修改现有 `mapper/SubmissionMapper.java`，用下面的完整内容替换原文件。先选最早的待处理 ID，再凭 `status = 'PENDING'` 条件更新，更新到一行才领取成功。编译和执行期间不持有数据库事务。20 分钟都没结束的 `RUNNING` 会在 Worker 下一次轮询时收尾为 `SYSTEM_ERROR`。该记录不会自动重判，用户可以重新提交。这个时限是整个任务的恢复阈值，和单用例限时是两回事。

```java
package com.persimmon.pojbackend.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.persimmon.pojbackend.entity.Submission;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface SubmissionMapper extends BaseMapper<Submission> {

    @Select("""
            SELECT id FROM submission
            WHERE status = 'PENDING'
            ORDER BY id
            LIMIT 1
            """)
    Long nextPendingId();

    @Update("""
            UPDATE submission
            SET status = 'RUNNING', judge_started_at = CURRENT_TIMESTAMP(3)
            WHERE id = #{id} AND status = 'PENDING'
            """)
    int claim(@Param("id") long id);

    @Update("""
            UPDATE submission
            SET status = #{status}, judge_finished_at = CURRENT_TIMESTAMP(3)
            WHERE id = #{id} AND status = 'RUNNING'
            """)
    int finish(@Param("id") long id, @Param("status") String status);

    @Update("""
            UPDATE submission
            SET status = 'SYSTEM_ERROR', judge_finished_at = CURRENT_TIMESTAMP(3)
            WHERE status = 'RUNNING'
              AND judge_started_at < CURRENT_TIMESTAMP(3) - INTERVAL 20 MINUTE
            """)
    int recoverExpired();
}
```

下面的新 Java 文件路径都相对于 `POJbackend/src/main/java/com/persimmon/pojbackend`。

### `judge/JudgeVerdict.java`

```java
package com.persimmon.pojbackend.judge;

public enum JudgeVerdict {
    AC, WA, CE, RE, TLE, OLE, SYSTEM_ERROR
}
```

### `config/JudgeConfig.java`

```java
package com.persimmon.pojbackend.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration
@Profile("judge")
@EnableScheduling
public class JudgeConfig {
}
```

### `judge/JudgeWorker.java`

Worker 只在 `judge` Profile 激活时启动。同一 Docker 环境只启动一个 POJ 判题 Worker。真实模式启动后的第一次轮询会回收上次异常退出遗留的 POJ 判题容器。固定结果模式只用于本地测试数据库，开启后会将它领取的提交直接写成 `AC`。

```java
package com.persimmon.pojbackend.judge;

import com.persimmon.pojbackend.entity.Submission;
import com.persimmon.pojbackend.mapper.SubmissionMapper;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@Profile("judge")
public class JudgeWorker {
    private static final Logger log = LoggerFactory.getLogger(JudgeWorker.class);
    private final SubmissionMapper submissions;
    private final DockerJavaJudge judge;
    private final boolean fake;
    private boolean ready;

    public JudgeWorker(SubmissionMapper submissions, DockerJavaJudge judge,
                       @Value("${poj.judge.fake:false}") boolean fake) {
        this.submissions = submissions;
        this.judge = judge;
        this.fake = fake;
    }

    @Scheduled(fixedDelay = 1000)
    public void poll() {
        if (!ready) {
            try {
                if (!fake) {
                    judge.removeOrphanContainers();
                }
                ready = true;
            } catch (IOException ex) {
                log.warn("Could not initialize local judge: {}", ex.getMessage());
                return;
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }

        submissions.recoverExpired();
        Long id = submissions.nextPendingId();
        if (id == null || submissions.claim(id) != 1) {
            return;
        }

        JudgeVerdict verdict;
        try {
            Submission submission = submissions.selectById(id);
            if (submission == null) {
                throw new IllegalStateException("Claimed submission missing");
            }
            verdict = fake ? JudgeVerdict.AC : judge.evaluate(submission);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            // 保留 RUNNING，由遗留任务恢复逻辑收尾。
            return;
        } catch (IOException | RuntimeException ex) {
            ready = false;
            log.warn("Judging submission {} failed ({})", id, ex.getClass().getSimpleName());
            verdict = JudgeVerdict.SYSTEM_ERROR;
        }

        if (submissions.finish(id, verdict.name()) != 1) {
            log.warn("Submission {} was no longer RUNNING when finishing", id);
        }
    }
}
```

同一个 Spring 项目用第二个进程启动 Worker。为了沿用现有 Spring Security 配置，这个进程的 HTTP 监听只绑定到本机回环地址，开发时 Web API 继续使用原来的 8080。

在 `src/main/resources/application-judge.yml` 中写入以下内容。

```yaml
server:
  address: 127.0.0.1
  port: 8081

poj:
  judge:
    fake: ${POJ_JUDGE_FAKE:false}
    work-root: ${POJ_JUDGE_WORK_ROOT:./target/poj-judge-work}
    image: eclipse-temurin:21-jdk-jammy
```

`fixedDelay` 会在上一次轮询完成后再等待一秒。队列为空时就等待下一轮，有任务时一次完成一份提交。 [Spring 定时任务文档](https://docs.spring.io/spring-framework/docs/current/javadoc-api/org/springframework/scheduling/annotation/Scheduled.html)

## 3. 实现 Docker 执行器

先准备 Linux 镜像。验证时同时检查 Docker Desktop 的引擎类型和 JDK 版本。Java 编译和运行使用同一个镜像，Worker 启动容器时固定使用已拉取的镜像。 [Eclipse Temurin 官方镜像](https://hub.docker.com/_/eclipse-temurin)

```powershell
docker info --format '{{.OSType}}'
docker pull eclipse-temurin:21-jdk-jammy
docker run --rm --network none --entrypoint /opt/java/openjdk/bin/javac eclipse-temurin:21-jdk-jammy -version
```

编译容器读入 `Main.java`，在自己的临时目录生成 JAR，然后通过标准输出传回 Worker。每个运行容器只读挂载这个 JAR 和当前用例的输入文件。容器内由固定命令把文件重定向到 Java 的标准输入，不传入其他用例。容器的命令、挂载和资源选项由 Worker 生成，用户源码始终只作为数据文件处理。 [Docker 只读挂载](https://docs.docker.com/engine/storage/bind-mounts/) · [Docker 临时内存挂载](https://docs.docker.com/engine/storage/tmpfs/)

执行器先创建容器，再附加到容器的标准输出和错误输出。两个流并发读取并分别设置上限。Docker 的持久日志关闭。正常结束和异常退出都按容器 ID 清理，超时还会显式终止正在运行的容器。 [Docker start](https://docs.docker.com/reference/cli/docker/container/start/) · [Docker 日志驱动](https://docs.docker.com/engine/logging/configure/)

题目限时按 Docker 报告的容器运行时长判定，包含固定入口命令和 JVM 启动，容器创建不计入题目时间。为了给 Docker Desktop 的启动留余量，附加进程的看门狗最多等待「题目限时 + 5 秒」。因此挂住的程序可能在标称限时之后才被终止，判定仍以容器开始和结束时间为准。Docker 未启动程序、命令失败或状态无法确认时，写 `SYSTEM_ERROR`。 [Docker inspect](https://docs.docker.com/reference/cli/docker/container/inspect/)

### `judge/DockerRunner.java`

```java
package com.persimmon.pojbackend.judge;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("judge")
public class DockerRunner {
    private static final String LABEL = "com.persimmon.poj.judge=local";
    private static final Duration CLI_LIMIT = Duration.ofSeconds(5);
    private static final int CLI_OUTPUT_LIMIT = 16 * 1024;
    private static final byte[] EMPTY = new byte[0];
    private static final String STATE_FORMAT =
            "{{.State.Status}}|{{.State.StartedAt}}|{{.State.FinishedAt}}|"
            + "{{.State.ExitCode}}|{{.State.OOMKilled}}|{{.State.Error}}";

    private final String image;

    public DockerRunner(@Value("${poj.judge.image}") String image) {
        this.image = image;
    }

    public Result run(List<String> mounts, String script, int memoryMb,
                      Duration timeLimit, int outputLimit) throws IOException, InterruptedException {
        String name = "poj-judge-" + UUID.randomUUID();
        List<String> create = new ArrayList<>(List.of(
                "create", "--name", name, "--label", LABEL, "--pull", "never",
                "--network", "none", "--user", "10001:10001", "--cap-drop", "ALL",
                "--security-opt", "no-new-privileges=true", "--read-only", "--init",
                "--cpus", "1", "--memory", memoryMb + "m", "--memory-swap", memoryMb + "m",
                "--pids-limit", "64", "--log-driver", "none", "--shm-size", "4m",
                "--tmpfs", "/tmp:size=16m,mode=1777,noexec,nosuid,nodev",
                "--workdir", "/tmp", "--entrypoint", "/bin/sh"));
        for (String mount : mounts) {
            create.add("--mount");
            create.add(mount);
        }
        create.addAll(List.of(image, "-c", script));

        try {
            control(create, "create");
            Capture attached = cli(List.of("start", "--attach", name),
                    timeLimit.plusSeconds(5), outputLimit);
            if (attached.overflow()) {
                return new Result(false, true, false, -1, EMPTY);
            }

            State state = inspect(name);
            if (attached.timedOut() && "running".equals(state.status())) {
                // 此时 Java 可能恰好已退出。wait/inspect 确认最终状态。
                cli(List.of("kill", name), CLI_LIMIT, CLI_OUTPUT_LIMIT);
                control(List.of("wait", name), "wait");
                state = inspect(name);
            }
            if (!"exited".equals(state.status()) || !state.error().isBlank()) {
                throw new IOException("Docker container did not finish normally");
            }

            Duration elapsed = Duration.between(
                    Instant.parse(state.startedAt()), Instant.parse(state.finishedAt()));
            if (elapsed.compareTo(timeLimit) > 0) {
                return new Result(true, false, state.oomKilled(), state.exitCode(), EMPTY);
            }
            if (attached.timedOut() || (state.exitCode() == 0 && attached.exitCode() != 0)) {
                throw new IOException("Docker output attachment failed");
            }
            return new Result(false, false, state.oomKilled(), state.exitCode(), attached.stdout());
        } finally {
            remove(name);
        }
    }

    public static String readOnlyMount(Path localFile, String target) throws IOException {
        String path = localFile.toAbsolutePath().normalize().toString();
        if (path.contains(",") || path.contains("\"")) {
            throw new IOException("Judge work path cannot contain a comma or quote");
        }
        return "type=bind,source=" + path + ",target=" + target + ",readonly";
    }

    public void removeOrphans() throws IOException, InterruptedException {
        String ids = control(List.of("ps", "-aq", "--filter", "label=" + LABEL), "list");
        for (String id : ids.lines().filter(line -> !line.isBlank()).toList()) {
            remove(id.strip());
        }
    }

    private State inspect(String name) throws IOException, InterruptedException {
        String raw = control(List.of("inspect", "--format", STATE_FORMAT, name), "inspect");
        String[] fields = raw.strip().split("\\|", 6);
        if (fields.length != 6) {
            throw new IOException("Unexpected Docker container state");
        }
        return new State(fields[0], fields[1], fields[2], Integer.parseInt(fields[3]),
                Boolean.parseBoolean(fields[4]), fields[5]);
    }

    private void remove(String name) throws IOException, InterruptedException {
        Capture result = cli(List.of("rm", "-f", name), CLI_LIMIT, CLI_OUTPUT_LIMIT);
        String stderr = new String(result.stderr(), StandardCharsets.UTF_8);
        if (result.timedOut() || result.overflow()
                || (result.exitCode() != 0 && !stderr.contains("No such container"))) {
            throw new IOException("Docker cleanup failed");
        }
    }

    private String control(List<String> args, String operation) throws IOException, InterruptedException {
        Capture result = cli(args, CLI_LIMIT, CLI_OUTPUT_LIMIT);
        if (result.timedOut() || result.overflow() || result.exitCode() != 0) {
            throw new IOException("Docker " + operation + " failed");
        }
        return new String(result.stdout(), StandardCharsets.UTF_8);
    }

    private static Capture cli(List<String> args, Duration budget, int limit)
            throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(args.size() + 1);
        command.add("docker");
        command.addAll(args);
        Process process = new ProcessBuilder(command).start();
        AtomicBoolean overflow = new AtomicBoolean();
        FutureTask<byte[]> stdout = new FutureTask<>(
                () -> readBounded(process.getInputStream(), limit, overflow));
        FutureTask<byte[]> stderr = new FutureTask<>(
                () -> readBounded(process.getErrorStream(), limit, overflow));
        Thread.startVirtualThread(stdout);
        Thread.startVirtualThread(stderr);
        long deadline = System.nanoTime() + budget.toNanos();

        try {
            process.getOutputStream().close();
            while (!process.waitFor(20, TimeUnit.MILLISECONDS)) {
                if (overflow.get()) {
                    return new Capture(-1, EMPTY, EMPTY, false, true);
                }
                if (System.nanoTime() - deadline >= 0) {
                    return new Capture(-1, EMPTY, EMPTY, true, false);
                }
            }
            byte[] out = stdout.get(2, TimeUnit.SECONDS);
            byte[] err = stderr.get(2, TimeUnit.SECONDS);
            return new Capture(process.exitValue(), out, err, false, overflow.get());
        } catch (ExecutionException | TimeoutException ex) {
            throw new IOException("Could not read Docker streams", ex);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
            stdout.cancel(true);
            stderr.cancel(true);
        }
    }

    private static byte[] readBounded(InputStream stream, int limit, AtomicBoolean overflow)
            throws IOException {
        try (stream) {
            byte[] data = stream.readNBytes(limit + 1);
            if (data.length > limit) {
                overflow.set(true);
            }
            return data;
        }
    }

    public record Result(boolean timedOut, boolean overflow, boolean oomKilled,
                         int exitCode, byte[] stdout) {}

    private record Capture(int exitCode, byte[] stdout, byte[] stderr,
                           boolean timedOut, boolean overflow) {}

    private record State(String status, String startedAt, String finishedAt,
                         int exitCode, boolean oomKilled, String error) {}
}
```

这里的 `--init` 帮助容器管理子进程。每个用例都有自己的容器和临时文件系统。源文件、输入文件和 JAR 的宿主机挂载都是只读的。不要把宿主机项目根目录或测试用例目录整体挂进去。 [Docker 容器运行选项](https://docs.docker.com/reference/cli/docker/container/run/)

### `judge/DockerJavaJudge.java`

容器内只执行固定命令。编译关闭注解处理，入口约定为默认包中的 `public class Main`，文件名固定为 `Main.java`。编译预算 20 秒、512 MiB；用例执行使用题目的时间、内存设置。Java 21 本身也有内存开销，建议先用 128 MiB 或 256 MiB 的题目联调。编译错误和执行输出只用于 Worker 判定，用户接口返回状态。

```java
package com.persimmon.pojbackend.judge;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.persimmon.pojbackend.entity.Problem;
import com.persimmon.pojbackend.entity.ProblemTestCase;
import com.persimmon.pojbackend.entity.Submission;
import com.persimmon.pojbackend.mapper.ProblemMapper;
import com.persimmon.pojbackend.mapper.ProblemTestCaseMapper;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("judge")
public class DockerJavaJudge {
    private static final int COMPILE_OUTPUT_LIMIT = 1024 * 1024;
    private static final int RUN_OUTPUT_LIMIT = 128 * 1024;
    private static final String COMPILE = """
            mkdir /tmp/classes || exit 70
            /opt/java/openjdk/bin/javac -encoding UTF-8 -proc:none -d /tmp/classes /Main.java || exit 65
            test -f /tmp/classes/Main.class || exit 65
            /opt/java/openjdk/bin/jar --create --file /tmp/program.jar -C /tmp/classes . || exit 70
            exec /bin/cat /tmp/program.jar
            """;
    private static final String RUN = """
            exec /opt/java/openjdk/bin/java -Dfile.encoding=UTF-8 -XX:ActiveProcessorCount=1 \
                -XX:-UsePerfData -Xms8m -cp /program.jar Main < /stdin.txt
            """;

    private final ProblemMapper problems;
    private final ProblemTestCaseMapper testCases;
    private final DockerRunner docker;
    private final Path workRoot;

    public DockerJavaJudge(ProblemMapper problems, ProblemTestCaseMapper testCases, DockerRunner docker,
                          @Value("${poj.judge.work-root}") String workRoot) {
        this.problems = problems;
        this.testCases = testCases;
        this.docker = docker;
        this.workRoot = Path.of(workRoot).toAbsolutePath().normalize();
    }

    public void removeOrphanContainers() throws IOException, InterruptedException {
        docker.removeOrphans();
    }

    public JudgeVerdict evaluate(Submission submission) throws IOException, InterruptedException {
        Problem problem = problems.selectById(submission.getProblemId());
        if (problem == null || !"JAVA".equals(submission.getLanguage())) {
            return JudgeVerdict.SYSTEM_ERROR;
        }

        List<ProblemTestCase> cases = testCases.selectList(Wrappers.<ProblemTestCase>lambdaQuery()
                .eq(ProblemTestCase::getProblemId, problem.getId())
                .orderByAsc(ProblemTestCase::getCaseNo));
        if (cases.isEmpty()) {
            return JudgeVerdict.SYSTEM_ERROR;
        }

        Files.createDirectories(workRoot);
        Path work = Files.createTempDirectory(workRoot, "submission-");
        Path source = work.resolve("Main.java");
        Path program = work.resolve("program.jar");
        Path input = work.resolve("stdin.txt");
        try {
            Files.writeString(source, submission.getSourceCode(), StandardCharsets.UTF_8);
            DockerRunner.Result compilation = docker.run(
                    List.of(DockerRunner.readOnlyMount(source, "/Main.java")),
                    COMPILE, 512, Duration.ofSeconds(20), COMPILE_OUTPUT_LIMIT);
            if (compilation.timedOut() || compilation.overflow() || compilation.oomKilled()
                    || compilation.exitCode() == 65) {
                return JudgeVerdict.CE;
            }
            if (compilation.exitCode() != 0 || compilation.stdout().length == 0) {
                return JudgeVerdict.SYSTEM_ERROR;
            }
            Files.write(program, compilation.stdout());

            for (ProblemTestCase testCase : cases) {
                Files.writeString(input, testCase.getInputData(), StandardCharsets.UTF_8);
                DockerRunner.Result run = docker.run(
                        List.of(DockerRunner.readOnlyMount(program, "/program.jar"),
                                DockerRunner.readOnlyMount(input, "/stdin.txt")),
                        RUN, problem.getMemoryLimitMb(), Duration.ofMillis(problem.getTimeLimitMs()),
                        RUN_OUTPUT_LIMIT);
                JudgeVerdict verdict = check(run, testCase.getExpectedOutput());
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

    static JudgeVerdict check(DockerRunner.Result run, String expected) {
        if (run.overflow()) {
            return JudgeVerdict.OLE;
        }
        if (run.timedOut()) {
            return JudgeVerdict.TLE;
        }
        if (run.oomKilled() || run.exitCode() != 0) {
            return JudgeVerdict.RE;
        }

        try {
            String actual = StandardCharsets.UTF_8.newDecoder()
                    .decode(ByteBuffer.wrap(run.stdout())).toString();
            return normalize(actual).equals(normalize(expected)) ? JudgeVerdict.AC : JudgeVerdict.WA;
        } catch (CharacterCodingException ex) {
            return JudgeVerdict.WA;
        }
    }

    private static String normalize(String text) {
        String lf = text.replace("\r\n", "\n");
        return lf.endsWith("\n") ? lf.substring(0, lf.length() - 1) : lf;
    }
}
```

输出比较将 CRLF 改为 LF，双方最多忽略一个末尾换行。其余空格和空行保留。例如 `5\n`、`5\r\n` 和 `5` 等价，`5 \n` 和 `5\n\n` 则与 `5` 不等价。

## 4. 联调顺序

先执行 `v4_judge.sql`。两个 PowerShell 窗口都在 `E:\Projects\POJ\POJbackend` 下启动，现有的 `.env` 继续提供数据库和 JWT 配置。

1. **启动 Web API。** 在第一个窗口执行 `mvn spring-boot:run`。用已有管理员流程发布一道 `A + B`，题目限制先用 1000 ms、128 MiB。确认样例和隐藏用例都已入库。
2. **验证任务流转。** 在独立的本地测试库只留一条用于本次验证的 `PENDING` 提交。第二个窗口先启动固定结果模式。通过提交详情看到这条记录变成 `AC` 后，停止这个 Worker。
3. **切换到真实模式。** 清掉固定结果的环境变量，确认 Docker Desktop 已经启动 Linux 引擎，再启动 Worker。重新提交源代码，每条新提交应得到实际判定。
4. **检查清理和恢复。** 每次判题完成后检查本地 Docker，确认没有遗留的 POJ 容器。在本地测试库单独验证过期的 `RUNNING` 会进入 `SYSTEM_ERROR`。

固定结果模式与真实模式的命令分别如下。在第二个窗口用 `Ctrl+C` 停掉固定结果模式，再执行第二段。

```powershell
$env:POJ_JUDGE_FAKE = 'true'
mvn spring-boot:run '-Dspring-boot.run.profiles=judge'
```

```powershell
Remove-Item Env:POJ_JUDGE_FAKE -ErrorAction SilentlyContinue
mvn spring-boot:run '-Dspring-boot.run.profiles=judge'
```

如果容器报工作路径无法挂载，在 Worker 的窗口设置 `POJ_JUDGE_WORK_ROOT` 为 Docker Desktop 可访问的 Windows 目录，再重启 Worker。默认目录是 `POJbackend/target/poj-judge-work`。成功完成的任务会删除自己的工作目录。若 Worker 被强制退出，上次工作目录可能还在。停止 Worker 后，可以在该根目录里清理确认属于已结束任务的临时文件。

### HTTP 验收请求

沿用你现在的 HTTP Client 配置。下面的 `{{userToken}}`、`{{problemId}}` 和 `{{submissionId}}` 分别使用普通用户令牌、已发布题目 ID 和提交接口返回的 ID。

```http
### 正确的 A + B 提交
POST http://localhost:8080/api/problems/{{problemId}}/submissions
Authorization: Bearer {{userToken}}
Content-Type: application/json

{
  "language": "JAVA",
  "sourceCode": "import java.util.Scanner;\npublic class Main {\n    public static void main(String[] args) {\n        Scanner sc = new Scanner(System.in);\n        System.out.println(sc.nextInt() + sc.nextInt());\n    }\n}\n"
}

### 轮询详情，观察 submission.status 最终为 AC
GET http://localhost:8080/api/submissions/{{submissionId}}
Authorization: Bearer {{userToken}}
```

分别替换 `main` 方法体，重新提交，核对终态。

| 用例 | 改动 | 预期 |
| --- | --- | --- |
| 答案错误 | 输出 `0`，确保至少一个测试的正确答案非零 | `WA` |
| 编译失败 | 声明 `int value = ;` | `CE` |
| 运行异常 | `throw new IllegalStateException("demo");` | `RE` |
| 运行超时 | 使用 `Thread.sleep(60000);`，同时在 `main` 签名声明 `throws Exception` | `TLE` |
| 输出过多 | `System.out.print("x".repeat(200_000));` | `OLE` |

在 Worker 关闭时，可以将本地测试库中专门为恢复测试创建的一条 `PENDING` 改为过期的 `RUNNING`。把 `1` 换成那条提交的 ID，执行后再启动 Worker。

```sql
USE poj;
SET @submission_id = 1;

UPDATE submission
SET status = 'RUNNING', judge_started_at = CURRENT_TIMESTAMP(3) - INTERVAL 25 MINUTE
WHERE id = @submission_id AND status = 'PENDING';

SELECT id, status, judge_started_at, judge_finished_at
FROM submission
WHERE id = @submission_id;
```

重新查询，应看到状态变为 `SYSTEM_ERROR` 并填入结束时间。检查运行中的和已退出的容器可以用以下命令，任务全部结束时应没有结果。

```powershell
docker ps -a --filter 'label=com.persimmon.poj.judge=local'
```

验收时，确认正确答案跑过多条用例后得到 `AC`，错误答案得到对应结果，超时和输出过多的容器会被清理。再用第二个用户查看该提交，应继续得到 `404`。
