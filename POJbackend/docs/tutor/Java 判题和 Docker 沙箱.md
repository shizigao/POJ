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


