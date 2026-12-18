package com.persimmon.pojjudge.judge;

import com.persimmon.pojjudge.dto.JudgeTask;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.StandardOpenOption;


/**
 * 根据题目限制和测试用例评测一份 Java 提交。
 * 每份提交编译一次，再为每个用例创建独立的运行容器，遇到首个失败就返回结果。
 */
@Component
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


    private final DockerRunner docker;
    /** 宿主机上的工作根目录，每份提交会在其中创建独立的临时子目录。 */
    private final Path workRoot;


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


    /**
     * 用领取响应里的源码、限制和用例评测一份提交。
     * 编译一次，每个用例启动一个运行容器，首个失败决定整份提交的结果。
     */
    public JudgeVerdict evaluate(JudgeTask task) throws IOException, InterruptedException {
        if (!"JAVA".equals(task.language()) || task.testCases().isEmpty()) {
            return JudgeVerdict.SYSTEM_ERROR;
        }

        Files.createDirectories(workRoot);
        Path work = Files.createTempDirectory(workRoot, "submission-");
        Path source = work.resolve("Main.java");
        Path program = work.resolve("program.jar");
        Path input = work.resolve("stdin.txt");

        try {
            Files.writeString(source, task.sourceCode(), StandardCharsets.UTF_8);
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

            for (JudgeTask.TestCase testCase : task.testCases()) {
                Files.writeString(input, testCase.input(), StandardCharsets.UTF_8);
                DockerRunner.Result run = docker.run(
                        List.of(DockerRunner.readOnlyMount(program, "/program.jar"),
                                DockerRunner.readOnlyMount(input, "/stdin.txt")),
                        RUN, task.memoryLimitMb(), Duration.ofMillis(task.timeLimitMs()),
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
