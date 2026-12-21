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



@Component
public class DockerJudge {
    private static final int COMPILE_OUTPUT_LIMIT = 1024 * 1024;
    private static final int RUN_OUTPUT_LIMIT = 128 * 1024;


    private final DockerRunner docker;
    /** 宿主机上的工作根目录，每份提交会在其中创建独立的临时子目录。 */
    private final Path workRoot;


    private final String workerId;
    private final boolean fake;
    private FileChannel lockChannel;
    private FileLock workerLock;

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
                docker.checkImages(languages.images());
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
        docker.checkImages(languages.images());
    }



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
