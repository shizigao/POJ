package com.persimmon.pojjudge.judge;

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
import org.springframework.stereotype.Component;

/**
 * 为一次编译或一次测试用例创建临时容器，负责资源隔离、输出采集、状态检查和清理。
 * Docker 命令通过宿主机的 CLI 执行，容器内运行调用方提供的固定脚本。
 */
@Component
public class DockerRunner {
    /* 标记同一 Docker 引擎上的本地判题容器，供 Worker 初始化时查找遗留容器。 */
    /** 只清理属于本 Worker ID 的容器。重启后复用相同 ID，才能找到上次的残留。 */
    private final String workerLabel;

    /** 创建、检查和删除等控制命令的等待上限，与题目的运行限时分开。 */
    private static final Duration CLI_LIMIT = Duration.ofSeconds(5);
    /** 控制命令的标准输出、标准错误各能读取的最大字节数。 */
    private static final int CLI_OUTPUT_LIMIT = 16 * 1024;
    /** 超时或输出溢出时用空数组表示没有可交给调用方的输出。 */
    private static final byte[] EMPTY = new byte[0];
    /** 让 docker inspect 按固定顺序输出容器状态、起止时间、退出码、内存超限和引擎错误。 */
    private static final String STATE_FORMAT =
            "{{.State.Status}}|{{.State.StartedAt}}|{{.State.FinishedAt}}|"
                    + "{{.State.ExitCode}}|{{.State.OOMKilled}}|{{.State.Error}}";

    public DockerRunner(@Value("${poj.judge.worker-id}") String workerId) {
        if (!workerId.matches("[a-zA-Z0-9_-]{1,40}")) {
            throw new IllegalArgumentException("Invalid poj.judge.worker-id");
        }
        this.workerLabel = "com.persimmon.poj.judge=" + workerId;
    }


    /**
     * 创建并运行单个容器，采集结果后尝试删除该容器。
     * 例如使用空挂载列表、脚本 {@code printf 5}、128 MiB、1 秒和 1024 字节上限，
     * 若容器如期完成，则返回退出码 0 和标准输出字节 {@code 5}，三个异常标志均为 false。
     *
     * @param mounts Docker 挂载参数列表，通常由 readOnlyMount 生成，空列表表示没有挂载文件
     * @param script Worker 在容器内交给 /bin/sh 执行的固定脚本
     * @param memoryMb 传给 Docker 的内存上限，单位为 MiB
     * @param timeLimit 容器运行的判定时限
     * @param outputLimit 标准输出和标准错误各自的字节上限
     * @return 容器运行结果，包含超时、输出溢出、内存超限、退出码和原始标准输出
     * @throws IOException Docker 命令、状态检查、输出采集或容器清理失败
     * @throws InterruptedException 当前线程等待 Docker 命令时被中断
     */
    public Result run(String image, List<String> mounts, String script, boolean execDir,
                      int memoryMb, Duration timeLimit, int outputLimit)
            throws IOException, InterruptedException {
        // 每次运行都使用独立名字，后续 start、inspect 和 rm 都指向同一容器。
        String name = "poj-judge-" + UUID.randomUUID();
        List<String> create = new ArrayList<>(List.of(
                "create", "--name", name, "--label", workerLabel, "--pull", "never",
                // 禁用网络，使用非 root 用户，移除 Linux 额外权限并阻止提权。
                "--network", "none", "--user", "10001:10001", "--cap-drop", "ALL",
                // 根文件系统只读。init 会回收已经退出的子进程。
                "--security-opt", "no-new-privileges=true", "--read-only", "--init",
                // 内存与内存加交换空间的上限设为同值，避免额外的交换空间额度。
                "--cpus", "1", "--memory", memoryMb + "m", "--memory-swap", memoryMb + "m",
                // 限制进程数和共享内存，关闭 Docker 持久日志，给 /tmp 提供限量内存文件系统。
                "--pids-limit", "64", "--log-driver", "none", "--shm-size", "4m",
                "--tmpfs", "/tmp:size=16m,mode=1777,noexec,nosuid,nodev",
                "--workdir", "/tmp", "--entrypoint", "/bin/sh"));
        for (String mount : mounts) {
            // 默认 /tmp 仍然 noexec。只有 C++ 用例容器需要执行机器码。
            if (execDir) {
                create.addAll(List.of("--tmpfs",
                        "/poj-exec:rw,exec,nosuid,nodev,size=4m,mode=1777"));
            }
            create.add("--mount");
            create.add(mount);
        }
        create.addAll(List.of(image, "-c", script));

        try {
            control(create, "create");
            // attach 把容器的实时输出交给本地 CLI。多出的 5 秒是 Docker 操作余量。
            Capture attached = cli(List.of("start", "--attach", name),
                    timeLimit.plusSeconds(5), outputLimit);
            if (attached.overflow()) {
                return new Result(false, true, false, -1, EMPTY);
            }

            State state = inspect(name);
            if (attached.timedOut() && "running".equals(state.status())) {
                // 本地 CLI 超时不代表容器已停。检查后容器也可能恰好结束，最后以 wait/inspect 为准。
                cli(List.of("kill", name), CLI_LIMIT, CLI_OUTPUT_LIMIT);
                control(List.of("wait", name), "wait");
                state = inspect(name);
            }
            if (!"exited".equals(state.status()) || !state.error().isBlank()) {
                throw new IOException("Docker container did not finish normally");
            }

            // 题目用时取容器的起止时间，包含入口脚本和 JVM 启动，容器创建发生在计时前。
            Duration elapsed = Duration.between(
                    Instant.parse(state.startedAt()), Instant.parse(state.finishedAt()));
            if (elapsed.compareTo(timeLimit) > 0) {
                return new Result(true, false, state.oomKilled(), state.exitCode(), EMPTY);
            }
            if (attached.timedOut() || (state.exitCode() == 0 && attached.exitCode() != 0)) {
                // 容器若正常完成而附加进程失败，捕获的输出就不能用于比较答案。
                throw new IOException("Docker output attachment failed");
            }
            return new Result(false, false, state.oomKilled(), state.exitCode(), attached.stdout());
        } finally {
            // 即使中途返回输出溢出或抛异常，也尝试强制删除容器。
            remove(name);
        }
    }

    /**
     * 把宿主机文件和容器路径组装成一条 Docker 只读绑定挂载参数。
     * 绑定挂载让容器直接访问指定的宿主文件，readonly 禁止通过该挂载修改文件。
     * 例如宿主路径为 {@code C:\work\Main.java}、目标为 {@code /Main.java} 时，
     * 返回 {@code type=bind,source=C:\work\Main.java,target=/Main.java,readonly}。
     *
     * @param localFile 宿主机文件路径，方法会将其转为规范化的绝对路径
     * @param target 容器内的挂载目标路径
     * @return 传给 Docker 的挂载描述
     * @throws IOException 宿主机路径包含会干扰挂载参数分隔的逗号或引号
     */
    public static String readOnlyMount(Path localFile, String target) throws IOException {
        String path = localFile.toAbsolutePath().normalize().toString();
        if (path.contains(",") || path.contains("\"")) {
            throw new IOException("Judge work path cannot contain a comma or quote");
        }
        return "type=bind,source=" + path + ",target=" + target + ",readonly";
    }


    /** 启动时调用。调用者先取得该 Worker ID 的本机文件锁。 */
    public void removeOrphans() throws IOException, InterruptedException {
        String ids = control(List.of("ps", "-aq", "--filter", "label=" + workerLabel), "list");
        for (String id : ids.lines().filter(line -> !line.isBlank()).toList()) {
            remove(id.strip());
        }
    }

    public void checkImages(List<String> images) throws IOException, InterruptedException {
        List<String> args = new ArrayList<>(List.of("image", "inspect", "--format", "{{.Id}}"));
        args.addAll(images);
        control(args, "image inspect " + images);
    }


    /**
     * 读取容器最近一次运行的引擎状态。
     * 例如检查正常结束的容器，会得到状态 exited、退出码 0 和空错误文本。
     *
     * @param name 容器名或 ID
     * @return 包含状态、起止时间、退出码、内存超限标志和错误文本的快照
     * @throws IOException Docker 检查命令失败或没有返回六个字段
     * @throws InterruptedException 当前线程等待 Docker 命令时被中断
     */
    private State inspect(String name) throws IOException, InterruptedException {
        String raw = control(List.of("inspect", "--format", STATE_FORMAT, name), "inspect");
        // 限制拆成六段，保留可能为空的最后一段，也允许错误文本中出现竖线。
        String[] fields = raw.strip().split("\\|", 6);
        if (fields.length != 6) {
            throw new IOException("Unexpected Docker container state");
        }
        return new State(fields[0], fields[1], fields[2], Integer.parseInt(fields[3]),
                Boolean.parseBoolean(fields[4]), fields[5]);
    }

    /**
     * 强制删除指定容器。容器已经不存在时也视为清理完成。
     * 无返回值。例如传入已删除的 abc123，Docker 报告 No such container 时，该方法正常结束。
     *
     * @param name 容器名或 ID
     * @throws IOException 删除超时、输出过大或 Docker 返回其他删除错误
     * @throws InterruptedException 当前线程等待 Docker 命令时被中断
     */
    private void remove(String name) throws IOException, InterruptedException {
        Capture result = cli(List.of("rm", "-f", name), CLI_LIMIT, CLI_OUTPUT_LIMIT);
        String stderr = new String(result.stderr(), StandardCharsets.UTF_8);
        if (result.timedOut() || result.overflow()
                || (result.exitCode() != 0 && !stderr.contains("No such container"))) {
            throw new IOException("Docker cleanup failed");
        }
    }

    /**
     * 用统一的等待时间和输出上限执行 Docker 控制命令。
     * 例如 args 为 {@code ["wait", "abc123"]}、operation 为 wait，
     * 若容器正常退出，Docker 命令输出可以是 {@code "0\n"}。
     *
     * @param args 传给 docker 的子命令与参数
     * @param operation 写入异常消息的操作名
     * @return 按 UTF-8 解码后的标准输出
     * @throws IOException 命令启动或输出读取失败，或命令超时、输出过大、退出码非零
     * @throws InterruptedException 当前线程等待 Docker 命令时被中断
     */
    private String control(List<String> args, String operation) throws IOException, InterruptedException {
        Capture result = cli(args, CLI_LIMIT, CLI_OUTPUT_LIMIT);
        if (result.timedOut() || result.overflow() || result.exitCode() != 0) {
            throw new IOException("Docker " + operation + " failed");
        }
        return new String(result.stdout(), StandardCharsets.UTF_8);
    }

    /**
     * 启动一个本地 Docker CLI 进程，并限制它的等待时间和输出采集量。
     * 例如传入 {@code ["ps", "-q"]}、5 秒和 16 KiB，空闲的 Docker 引擎
     * 可以返回退出码 0、空输出以及两个 false 标志。
     *
     * @param args docker 可执行文件之后的独立参数
     * @param budget 等待该进程结束的时间预算
     * @param limit 每个输出流的字节上限
     * @return CLI 进程的退出码、捕获的输出以及超时和溢出标志
     * @throws IOException 无法启动进程或读取输出
     * @throws InterruptedException 当前线程等待进程或输出时被中断
     */
    private static Capture cli(List<String> args, Duration budget, int limit)
            throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(args.size() + 1);
        command.add("docker");
        command.addAll(args);
        Process process = new ProcessBuilder(command).start();
        // 两个读取任务共享溢出标志。并行排空两个管道，防止任一管道写满后卡住进程。
        AtomicBoolean overflow = new AtomicBoolean();
        FutureTask<byte[]> stdout = new FutureTask<>(
                () -> readBounded(process.getInputStream(), limit, overflow));
        FutureTask<byte[]> stderr = new FutureTask<>(
                () -> readBounded(process.getErrorStream(), limit, overflow));
        Thread.startVirtualThread(stdout);
        Thread.startVirtualThread(stderr);
        // nanoTime 用于比较经过的时间，避免系统时钟被调整时影响本地等待。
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
            // 进程已退出，仍需给两个读取任务短暂时间来收完管道里的剩余字节。
            byte[] out = stdout.get(2, TimeUnit.SECONDS);
            byte[] err = stderr.get(2, TimeUnit.SECONDS);
            return new Capture(process.exitValue(), out, err, false, overflow.get());
        } catch (ExecutionException | TimeoutException ex) {
            throw new IOException("Could not read Docker streams", ex);
        } finally {
            // 这里只负责本地 CLI 和读取任务，容器由 run 的 finally 清理。
            if (process.isAlive()) {
                process.destroyForcibly();
            }
            stdout.cancel(true);
            stderr.cancel(true);
        }
    }

    /**
     * 读取并关闭一个输出流，额外读取一个字节来区分刚好到达上限和已经超过上限。
     * 例如输入为五个 ASCII 字节 {@code abcde}、上限为 3，返回 {@code abcd} 的字节，
     * 并将 overflow 置为 true。
     *
     * @param stream 待读取的标准输出或标准错误流
     * @param limit 允许的字节数
     * @param overflow 两个读取任务共用的溢出标志，超限时置为 true
     * @return 实际读取的原始字节，最多 limit + 1 个
     * @throws IOException 读取或关闭流失败
     */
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

    /**
     * 交给判题器的单次容器结果。例如正常输出 5 的运行退出码为 0，三个异常标志均为 false。
     *
     * @param timedOut 容器的实际运行时长是否超出时限
     * @param overflow 任一输出流是否超过字节上限
     * @param oomKilled Docker 是否报告容器因内存不足而被终止
     * @param exitCode 容器的退出码，输出溢出而提前返回时使用 -1
     * @param stdout 原始标准输出，可存放编译得到的 JAR 或运行得到的答案
     */
    public record Result(boolean timedOut, boolean overflow, boolean oomKilled,
                         int exitCode, byte[] stdout) {}

    /**
     * 本地 Docker CLI 的采集结果。例如 ps 正常结束时，exitCode 为 0 且两个标志为 false。
     *
     * @param exitCode CLI 进程的退出码，提前停止时使用 -1
     * @param stdout CLI 的标准输出字节
     * @param stderr CLI 的标准错误字节
     * @param timedOut 本地进程等待是否超过预算
     * @param overflow 任一输出流是否超过字节上限
     */
    private record Capture(int exitCode, byte[] stdout, byte[] stderr,
                           boolean timedOut, boolean overflow) {}

    /**
     * Docker 引擎报告的容器状态快照。例如正常结束时，状态为 exited，退出码为 0。
     *
     * @param status 容器状态，如 running 或 exited
     * @param startedAt 容器开始时间，保留 Docker 返回的文本
     * @param finishedAt 容器结束时间，保留 Docker 返回的文本
     * @param exitCode 容器的退出码
     * @param oomKilled Docker 是否报告容器因内存不足而被终止
     * @param error Docker 报告的引擎错误，正常情况下为空
     */
    private record State(String status, String startedAt, String finishedAt,
                         int exitCode, boolean oomKilled, String error) {}
}
