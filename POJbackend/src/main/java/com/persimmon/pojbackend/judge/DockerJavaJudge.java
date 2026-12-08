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

/**
 * 根据题目限制和测试用例评测一份 Java 提交。
 * 每份提交编译一次，再为每个用例创建独立的运行容器，遇到首个失败就返回结果。
 */
@Component
@Profile("judge")
public class DockerJavaJudge {
    /** 编译阶段每个输出流的上限。标准输出用于传回 JAR，标准错误用于传递编译诊断。 */
    private static final int COMPILE_OUTPUT_LIMIT = 1024 * 1024;
    /** 每个运行容器的标准输出和标准错误各自最多允许 128 KiB。 */
    private static final int RUN_OUTPUT_LIMIT = 128 * 1024;
    /**
     * 编译只读挂载的 Main.java，在容器临时目录生成类文件和 JAR。
     * -proc:none 关闭 Java 注解处理，避免在编译阶段运行注解处理器。
     * 65 表示编译失败或缺少期望的 Main.class，70 表示准备目录或打包失败。
     * 最后把 JAR 原始字节写入标准输出，供 Worker 在宿主机保存。
     */
    private static final String COMPILE = """
            mkdir /tmp/classes || exit 70
            /opt/java/openjdk/bin/javac -encoding UTF-8 -proc:none -d /tmp/classes /Main.java || exit 65
            test -f /tmp/classes/Main.class || exit 65
            /opt/java/openjdk/bin/jar --create --file /tmp/program.jar -C /tmp/classes . || exit 70
            exec /bin/cat /tmp/program.jar
            """;
    /**
     * 以 Main 为入口运行编译产物，把当前用例文件重定向到 Java 的标准输入。
     * JVM 按 1 个可用处理器设置运行参数，初始堆为 8 MiB，并关闭性能数据文件。
     */
    private static final String RUN = """
            exec /opt/java/openjdk/bin/java -Dfile.encoding=UTF-8 -XX:ActiveProcessorCount=1 \
                -XX:-UsePerfData -Xms8m -cp /program.jar Main < /stdin.txt
            """;

    private final ProblemMapper problems;
    private final ProblemTestCaseMapper testCases;
    private final DockerRunner docker;
    /** 宿主机上的工作根目录，每份提交会在其中创建独立的临时子目录。 */
    private final Path workRoot;

    /**
     * 准备判题器所依赖的数据库查询、容器执行器和工作目录。
     * 例如在项目后端目录启动时传入 {@code ./target/poj-judge-work}，
     * 得到使用该目录的绝对路径作为工作根目录的判题器。
     *
     * @param problems 读取题目和时间、内存限制的 Mapper
     * @param testCases 读取题目测试用例的 Mapper
     * @param docker 执行和清理 Docker 容器的组件
     * @param workRoot 配置中的宿主机工作目录，可以是相对路径
     */
    public DockerJavaJudge(ProblemMapper problems, ProblemTestCaseMapper testCases, DockerRunner docker,
                           @Value("${poj.judge.work-root}") String workRoot) {
        this.problems = problems;
        this.testCases = testCases;
        this.docker = docker;
        this.workRoot = Path.of(workRoot).toAbsolutePath().normalize();
    }

    /**
     * 委托容器执行器清理上次 Worker 异常退出后遗留的本地判题容器。
     * 无参数、无返回值。例如初始化时发现一个带本地判题标签的残留容器，会尝试删除它。
     *
     * @throws IOException 查询或清理容器失败
     * @throws InterruptedException 等待 Docker 命令时被中断
     */
    public void removeOrphanContainers() throws IOException, InterruptedException {
        docker.removeOrphans();
    }

    /**
     * 加载题目和测试用例，编译源码，再逐个用例运行并比较输出。
     * 例如提交能正确计算 A + B，且题目仅有输入 {@code "2 3\n"}、预期输出 {@code "5\n"}
     * 的用例，实际输出 {@code "5"} 且正常退出时返回 AC。
     *
     * @param submission Worker 已领取的提交，提供题目 ID、语言和源码
     * @return 所有用例通过时为 AC，遇到失败时返回对应结果，缺少判题所需数据时为 SYSTEM_ERROR
     * @throws IOException 读写临时文件、执行 Docker 命令或清理失败
     * @throws InterruptedException 等待 Docker 命令时被中断
     */
    public JudgeVerdict evaluate(Submission submission) throws IOException, InterruptedException {
        Problem problem = problems.selectById(submission.getProblemId());
        if (problem == null || !"JAVA".equals(submission.getLanguage())) {
            return JudgeVerdict.SYSTEM_ERROR;
        }

        // 按 caseNo 固定评测顺序，首个失败用例决定整份提交的结果。
        List<ProblemTestCase> cases = testCases.selectList(Wrappers.<ProblemTestCase>lambdaQuery()
                .eq(ProblemTestCase::getProblemId, problem.getId())
                .orderByAsc(ProblemTestCase::getCaseNo));
        if (cases.isEmpty()) {
            return JudgeVerdict.SYSTEM_ERROR;
        }

        Files.createDirectories(workRoot);
        Path work = Files.createTempDirectory(workRoot, "submission-");
        // 源码只挂载到编译容器。运行容器每次只挂载 JAR 和当前用例的输入文件。
        Path source = work.resolve("Main.java");
        Path program = work.resolve("program.jar");
        Path input = work.resolve("stdin.txt");
        try {
            Files.writeString(source, submission.getSourceCode(), StandardCharsets.UTF_8);
            DockerRunner.Result compilation = docker.run(
                    List.of(DockerRunner.readOnlyMount(source, "/Main.java")),
                    COMPILE, 512, Duration.ofSeconds(20), COMPILE_OUTPUT_LIMIT);
            // 编译自身的资源限制或退出码 65 归为 CE。其他非零退出或缺少 JAR 输出归为系统错误。
            if (compilation.timedOut() || compilation.overflow() || compilation.oomKilled()
                    || compilation.exitCode() == 65) {
                return JudgeVerdict.CE;
            }
            if (compilation.exitCode() != 0 || compilation.stdout().length == 0) {
                return JudgeVerdict.SYSTEM_ERROR;
            }
            Files.write(program, compilation.stdout());

            for (ProblemTestCase testCase : cases) {
                // 上一个容器已结束后才覆盖输入文件，预期输出留在 Worker 内存里做比较。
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
            // 先删除三个任务文件，再删除工作子目录。提前返回时也走这条清理路径。
            Files.deleteIfExists(input);
            Files.deleteIfExists(program);
            Files.deleteIfExists(source);
            Files.deleteIfExists(work);
        }
    }

    /**
     * 将一次运行的状态和标准输出转换为单个用例的判题结果。
     * 例如退出码为 0、三个异常标志均为 false，标准输出为 {@code "5\r\n"}，
     * 预期为 {@code "5\n"}，返回 AC。
     *
     * @param run 容器报告的异常标志、退出码和标准输出字节
     * @param expected 数据库保存的该用例预期输出
     * @return OLE、TLE 或 RE 等运行结果，正常退出时根据输出返回 AC 或 WA
     */
    static JudgeVerdict check(DockerRunner.Result run, String expected) {
        // 先判输出超限，再判超时、内存超限或异常退出。只有正常退出才比较答案。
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
            // 严格按 UTF-8 解码。非法字节序列会进入 catch 并按答案错误处理。
            String actual = StandardCharsets.UTF_8.newDecoder()
                    .decode(ByteBuffer.wrap(run.stdout())).toString();
            return normalize(actual).equals(normalize(expected)) ? JudgeVerdict.AC : JudgeVerdict.WA;
        } catch (CharacterCodingException ex) {
            return JudgeVerdict.WA;
        }
    }

    /**
     * 统一 Windows 和 Linux 换行，并容许输出末尾少写一个换行。
     * 例如 {@code "5\r\n"} 变成 {@code "5"}，而 {@code "5\n\n"} 变成 {@code "5\n"}。
     *
     * @param text 实际输出或预期输出
     * @return CRLF 改为 LF、末尾至多去掉一个 LF 的文本，其余字符保留
     */
    private static String normalize(String text) {
        String lf = text.replace("\r\n", "\n");
        return lf.endsWith("\n") ? lf.substring(0, lf.length() - 1) : lf;
    }
}
