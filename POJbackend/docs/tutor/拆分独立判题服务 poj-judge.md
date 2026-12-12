# 把判题 Worker 拆成独立的 poj-judge 服务

上一轮，Core 已经能通过 HTTP 发放判题任务和接收结果。这一轮新建一个可以独立启动的 Spring Boot 应用 `poj-judge`，把定时轮询、Java 判题和 Docker 调用移进去。先看已有的[内部接口实现](%E5%88%A4%E9%A2%98%E4%BB%BB%E5%8A%A1%E9%A2%86%E5%8F%96%E4%B8%8E%E7%BB%93%E6%9E%9C%E5%9B%9E%E6%8A%A5.md)，下面沿用你已经实现并测试过的请求和响应格式。

## 一、先看任务会经过哪些进程

```text
浏览器 ─── /api/** ──→ Gateway :8088 ──→ Core :8080 ──→ MySQL
                                          ↑
                             POST 领取、PUT 回报
                                          │
                                       poj-judge ──→ 本机 Docker CLI ──→ Linux 容器
```

1. 用户提交代码，Core 把提交保存为 `PENDING`。即使 `poj-judge` 停着，提交和查进度也能正常使用。
2. `poj-judge` 发 `POST /internal/judge/tasks/claim`。有任务时，Core 在短事务里把一行改为 `RUNNING`，随后把源码、限制、测试数据和本次 `claimToken` 放进 `200` 响应。`204` 代表这次没有任务给 Worker。
3. HTTP 领取请求此时已经结束。Worker 用 Docker 编译一次，再为每个测试用例启动一个运行容器。题目相关的数据都来自领取响应，Docker 执行期间 Core 的领取事务已经提交。
4. Worker 发 `PUT /internal/judge/tasks/{id}/result`。Core 核对本次领取凭证并更新提交终态，浏览器随后的查询就会看到结果。

这一轮只需要上一轮的数据库结构。Core 持有数据库和用户 JWT。`poj-judge` 持有服务令牌、Docker 配置和正在处理的任务。它主动向 Core 发请求，把自己配置成非 Web 应用即可，因此旧 Worker 用过的 `8081` 可以空出来。Gateway 现有的 `/api/**` 路由继续服务浏览器，Worker 用本机固定地址 `http://127.0.0.1:8080` 直连 Core。

## 二、新建独立的 Maven 项目

按 `poj-gateway` 的目录方式新建 `POJbackend/poj-judge/`。在 IDEA 的 Maven 面板导入 `POJbackend/pom.xml` 并刷新，Maven 会从聚合 POM 加载三个模块。JDK 选 21。下面路径以 `POJbackend/` 为起点。

```text
POJbackend/
├── pom.xml                              Maven 聚合 POM
├── poj-core/
├── poj-gateway/
└── poj-judge/
    ├── pom.xml
    └── src/main/
        ├── java/com/persimmon/pojjudge/
        │   ├── PojJudgeApplication.java
        │   ├── client/InternalJudgeClient.java
        │   ├── dto/JudgeTask.java
        │   ├── dto/JudgeResultRequest.java
        │   └── judge/
        │       ├── DockerRunner.java
        │       ├── DockerJavaJudge.java
        │       ├── JudgeVerdict.java
        │       └── JudgeWorker.java
        └── resources/application.yml
```

### 1. `poj-judge/pom.xml`

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>4.2.0</version>
        <relativePath/>
    </parent>

    <groupId>com.persimmon</groupId>
    <artifactId>poj-judge</artifactId>
    <version>0.0.1-SNAPSHOT</version>

    <properties>
        <java.version>21</java.version>
    </properties>

    <dependencies>
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-restclient</artifactId>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

`<relativePath/>` 让 Maven 按坐标解析 Spring Boot 父 POM。这个项目可以和 `poj-gateway` 一样各自构建。`spring-boot-starter-restclient` 提供阻塞式 HTTP 客户端的自动配置，并带入 Jackson 支持。写成「领取 → 判题 → 回报」的一段顺序代码时，`RestClient` 的同步调用能直接对应每一步。Gateway 使用 WebFlux 处理转发，Worker 的 Docker CLI 调用本身就在等待子进程结束，所以这里选同步客户端。可参阅 [Spring Boot 的 REST 客户端指南](https://docs.spring.io/spring-boot/reference/io/rest-client.html)和 [4.2.0 的 starter 依赖](https://github.com/spring-projects/spring-boot/blob/v4.2.0/starter/spring-boot-starter-restclient/build.gradle)。

### 2. `PojJudgeApplication.java`

```java
package com.persimmon.pojjudge;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class PojJudgeApplication {
    public static void main(String[] args) {
        SpringApplication.run(PojJudgeApplication.class, args);
    }
}
```

启动类放在根包 `com.persimmon.pojjudge`，Spring 会扫描它下面的客户端和判题组件。`@EnableScheduling` 注册调度支持，让 Worker 上的 `@Scheduled` 开始生效。

### 3. `src/main/resources/application.yml`

```yaml
spring:
  application:
    name: poj-judge
  main:
    web-application-type: none

poj:
  judge:
    core-base-url: ${POJ_CORE_BASE_URL:http://127.0.0.1:8080}
    service-token: ${POJ_JUDGE_SERVICE_TOKEN}
    fake: ${POJ_JUDGE_FAKE:false}
    work-root: ${POJ_JUDGE_WORK_ROOT:./target/poj-judge-work}
    image: ${POJ_JUDGE_IMAGE:eclipse-temurin:21-jdk-jammy}
```

令牌从进程环境注入，和 Core 配置的 `POJ_JUDGE_SERVICE_TOKEN` 使用同一个值。Core 的 `.env` 里还有数据库密码和 JWT 密钥，启动脚本只提取这一条服务令牌。`work-root` 的相对路径以启动目录为基准，所以后面的命令会先进入 `poj-judge`。`fake` 默认关闭，开启仅用于开发环境的 HTTP 联调。

## 三、用本地 Java 类型接住 HTTP 的 JSON

### 1. `dto/JudgeTask.java`

对应 Core 的 `JudgeTaskVO`。字段名和类型对上，Jackson 就能把响应 JSON 反序列化成 Java 对象。提交 ID 继续用字符串，和 Core 的线格式一致。Core 在接收回报的路径参数时再按自己的 `long` 类型绑定。

```java
package com.persimmon.pojjudge.dto;

import java.util.List;
import java.util.UUID;

public record JudgeTask(
        String submissionId,
        UUID claimToken,
        String problemId,
        String language,
        String sourceCode,
        int timeLimitMs,
        int memoryLimitMb,
        List<TestCase> testCases) {

    public record TestCase(int caseNo, String input, String expectedOutput) {}
}
```

### 2. `dto/JudgeResultRequest.java`

```java
package com.persimmon.pojjudge.dto;

import com.persimmon.pojjudge.judge.JudgeVerdict;
import java.util.UUID;

public record JudgeResultRequest(UUID claimToken, JudgeVerdict status) {}
```

这两个小类型分别对应响应和请求。比如 `new JudgeResultRequest(task.claimToken(), JudgeVerdict.WA)` 会发出包含 `claimToken` 和 `"status":"WA"` 的 JSON。两个项目各有自己的 Java 类型，因此只要请求、响应和枚举值兼容，Core 和 Worker 的 Java 包名就可以各自演进。这里把现有的 `JudgeVerdict.java` 复制到新项目的 `judge/`，将包名改为 `package com.persimmon.pojjudge.judge;`。Core 里的枚举保留给它自己的请求校验和状态更新使用。

## 四、封装两个 HTTP 调用

新建 `client/InternalJudgeClient.java`。

```java
    package com.persimmon.pojjudge.client;

    import com.persimmon.pojjudge.dto.JudgeResultRequest;
    import com.persimmon.pojjudge.dto.JudgeTask;
    import java.net.http.HttpClient;
    import java.time.Duration;
    import org.springframework.beans.factory.annotation.Value;
    import org.springframework.http.HttpStatus;
    import org.springframework.http.MediaType;
    import org.springframework.http.ResponseEntity;
    import org.springframework.http.client.JdkClientHttpRequestFactory;
    import org.springframework.stereotype.Component;
    import org.springframework.web.client.RestClient;
    import org.springframework.web.client.RestClientException;

    @Component
    public class InternalJudgeClient {
        private static final String TASKS = "/internal/judge/tasks";

        private final RestClient http;

        public InternalJudgeClient(
                RestClient.Builder builder,
                @Value("${poj.judge.core-base-url}") String baseUrl,
                @Value("${poj.judge.service-token}") String serviceToken) {
            if (serviceToken.isBlank()) {
                throw new IllegalArgumentException("POJ_JUDGE_SERVICE_TOKEN must be set");
            }

            HttpClient transport = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(2))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
            JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(transport);
            requestFactory.setReadTimeout(Duration.ofSeconds(5));

            this.http = builder
                    .baseUrl(baseUrl)
                    .requestFactory(requestFactory)
                    .defaultHeaders(headers -> headers.setBearerAuth(serviceToken))
                    .build();
        }

        public JudgeTask claim() {
            ResponseEntity<JudgeTask> response = http.post()
                    .uri(TASKS + "/claim")
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .toEntity(JudgeTask.class);
            if (response.getStatusCode() == HttpStatus.NO_CONTENT) {
                return null;
            }

            JudgeTask task = response.getBody();
            if (response.getStatusCode() != HttpStatus.OK || task == null) {
                throw new RestClientException("Unexpected response from judge claim");
            }
            return task;
        }

        public void report(String submissionId, JudgeResultRequest result) {
            ResponseEntity<Void> response = http.put()
                    .uri(TASKS + "/{id}/result", submissionId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(result)
                    .retrieve()
                    .toBodilessEntity();
            if (response.getStatusCode() != HttpStatus.NO_CONTENT) {
                throw new RestClientException("Unexpected response from judge report");
            }
        }
    }
```

`RestClient` 负责组装 HTTP 和转换 JSON，底层的 JDK `HttpClient` 负责网络连接。连接超时和读取超时限制的是 Worker 等 Core 响应的时间，和容器的题目限时分开。关闭重定向让这个客户端只向配置的地址发请求。`retrieve()` 默认会把 `4xx` 和 `5xx` 转成异常，连接、读取等 I/O 故障通常表现为 `ResourceAccessException`。`toEntity()` 同时提供状态码和响应体，正好用来区分 `200` 和 `204`。参阅 [Spring Framework 的 RestClient 指南](https://docs.spring.io/spring-framework/reference/integration/rest-clients.html)和 [JDK 请求工厂 API](https://docs.spring.io/spring-framework/docs/7.1.x/javadoc-api/org/springframework/http/client/JdkClientHttpRequestFactory.html)。

这里有两个凭证，分别回答两个问题。

| 凭证 | 出现在哪里 | Core 用它判断什么 |
| --- | --- | --- |
| `POJ_JUDGE_SERVICE_TOKEN` | 两个请求的 `Authorization: Bearer …` | 调用者有没有资格使用内部接口 |
| `claimToken` | Core 在领取响应里生成并返回，Worker 在回报 JSON 中带上 | 这份结果是否属于该提交的本次领取 |

这个 HTTP 客户端专用于 Core 的内部接口。当前地址是本机回环地址，跨机器部署时，使用 HTTPS 和受控的内部网络来传输令牌、源码和隐藏用例。

## 五、把现有 Docker 判题器搬过去

### 1. 迁移 `DockerRunner.java`

先复制 Core 的 `poj-core/src/main/java/com/persimmon/pojbackend/judge/DockerRunner.java` 到新项目的 `judge/`，把包名改成 `com.persimmon.pojjudge.judge`。删除 `Profile` 的 import 和 `@Profile("judge")`，保留 `@Component`。构造函数里的 `@Value("${poj.judge.image}")` 正好读取新配置。

它已经负责 Docker CLI、容器限制、输出采集和清理，直接沿用。这次 HTTP 发生在两个 Spring Boot 进程之间。Worker 与 Docker 的连接仍然是 `ProcessBuilder` 启动宿主机的 Docker CLI，由 CLI 联系 Docker Desktop 的 Linux 引擎。测试容器从已有挂载读取编译产物和当前输入，预期输出留在 Worker 的内存里比较。需要回看这里每一步的原理时，可以找[判题与 Docker 沙箱原理入门](%E5%88%A4%E9%A2%98%E4%B8%8E%20Docker%20%E6%B2%99%E7%AE%B1%E5%8E%9F%E7%90%86%E5%85%A5%E9%97%A8.md)。

### 2. 迁移 `DockerJavaJudge.java`

同样从 Core 复制到新项目。保留编译脚本 `COMPILE`、运行脚本 `RUN`、两个输出上限、`removeOrphanContainers()`、输出判断 `check()` 和归一化 `normalize()`。这几个部分只依赖容器结果和字符串。

把文件开头的包名、import 和类注解改成下面这样，保留类声明之后的常量。用新的构造函数替换旧构造函数，删除原来的 `ProblemMapper` 和 `ProblemTestCaseMapper` 两个字段及对应的旧构造函数注释。

```java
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

@Component
public class DockerJavaJudge {
```

```java
    private final DockerRunner docker;
    private final Path workRoot;

    public DockerJavaJudge(DockerRunner docker,
                           @Value("${poj.judge.work-root}") String workRoot) {
        this.docker = docker;
        this.workRoot = Path.of(workRoot).toAbsolutePath().normalize();
    }
```

再把旧的 `evaluate(Submission submission)` 连同方法注释替换为下面的版本。`task.testCases()` 已由 Core 按 `caseNo` 排好，按返回顺序执行就行。

```java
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
```

也可以把 `check()` 注释里的「数据库保存的该用例预期输出」改成「任务提供的该用例预期输出」。改完后，判题器接收一份 `JudgeTask`，返回一个 `JudgeVerdict`。

## 六、新 Worker 串起领取、执行和回报

新建 `judge/JudgeWorker.java`。`fixedDelay = 1000` 指本轮方法结束后等 1 秒再开始下一轮。一个 Worker 一次处理一份提交，下一轮在本轮的回报或有限重试之后才开始。可参阅 [Spring 的任务调度文档](https://docs.spring.io/spring-framework/reference/integration/scheduling.html#scheduling-annotation-support-scheduled)。

```java
package com.persimmon.pojjudge.judge;

import com.persimmon.pojjudge.client.InternalJudgeClient;
import com.persimmon.pojjudge.dto.JudgeResultRequest;
import com.persimmon.pojjudge.dto.JudgeTask;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

@Component
public class JudgeWorker {
    private static final Logger log = LoggerFactory.getLogger(JudgeWorker.class);
    private static final int MAX_REPORT_ATTEMPTS = 3;

    private final InternalJudgeClient core;
    private final DockerJavaJudge judge;
    private final boolean fake;
    private boolean ready;

    public JudgeWorker(InternalJudgeClient core, DockerJavaJudge judge,
                       @Value("${poj.judge.fake:false}") boolean fake) {
        this.core = core;
        this.judge = judge;
        this.fake = fake;
        if (fake) {
            log.warn("Fake judge enabled: claimed submissions will be reported as AC");
        }
    }

    @Scheduled(fixedDelay = 1000)
    public void poll() {
        try {
            if (!ready) {
                if (!fake) {
                    judge.removeOrphanContainers();
                }
                ready = true;
            }

            JudgeTask task = core.claim();
            if (task == null) {
                return;
            }

            log.info("Claimed submission {}", task.submissionId());
            JudgeVerdict verdict = evaluate(task);
            // 每次重试都用这一个对象，领取凭证和结果保持一致。
            reportWithRetry(task.submissionId(), new JudgeResultRequest(task.claimToken(), verdict));
        } catch (InterruptedException ex) {
            // 让 Spring 的关闭中断继续生效，遗留的 RUNNING 由 Core 处理。
            Thread.currentThread().interrupt();
        } catch (IOException ex) {
            log.warn("Could not initialize local Docker runner ({})", ex.getClass().getSimpleName());
        } catch (RestClientResponseException ex) {
            log.warn("Claim failed (HTTP {})", ex.getStatusCode().value());
        } catch (RestClientException ex) {
            log.warn("Claim failed ({})", ex.getClass().getSimpleName());
        }
    }

    private JudgeVerdict evaluate(JudgeTask task) throws InterruptedException {
        if (fake) {
            return JudgeVerdict.AC;
        }
        try {
            return judge.evaluate(task);
        } catch (IOException | RuntimeException ex) {
            ready = false;
            log.warn("Judging submission {} failed ({})",
                    task.submissionId(), ex.getClass().getSimpleName());
            return JudgeVerdict.SYSTEM_ERROR;
        }
    }

    private void reportWithRetry(String submissionId, JudgeResultRequest result)
            throws InterruptedException {
        for (int attempt = 1; attempt <= MAX_REPORT_ATTEMPTS; attempt++) {
            try {
                core.report(submissionId, result);
                log.info("Reported submission {} as {}", submissionId, result.status());
                return;
            } catch (ResourceAccessException ex) {
                log.warn("Report attempt {} for submission {} failed due to a network error",
                        attempt, submissionId);
            } catch (RestClientResponseException ex) {
                if (!ex.getStatusCode().is5xxServerError()) {
                    log.warn("Report rejected for submission {} (HTTP {})",
                            submissionId, ex.getStatusCode().value());
                    return;
                }
                log.warn("Report attempt {} for submission {} failed (HTTP {})",
                        attempt, submissionId, ex.getStatusCode().value());
            } catch (RestClientException ex) {
                log.warn("Unexpected report response for submission {} ({})",
                        submissionId, ex.getClass().getSimpleName());
                return;
            }

            if (attempt < MAX_REPORT_ATTEMPTS) {
                Thread.sleep(1000L * attempt);
            }
        }

        log.warn("Core did not acknowledge the report for submission {}", submissionId);
    }
}
```

### 领取超时和回报超时，分别会发生什么？

假设提交 `42` 正在排队。`POST /claim` 可能在 Core 已经将它改成 `RUNNING` 之后丢失响应。这时 Worker 没拿到源码和凭证。下一次轮询只会领取新的 `PENDING` 任务，遗留的 `42` 要等 Core 在后续领取请求中做过期收尾。本轮沿用 Core 的 20 分钟策略，过期后收尾为 `SYSTEM_ERROR`。这个时长从数据库记录的领取时间算起，涵盖整份评测和回报。

`PUT /42/result` 则有另一种情况。Core 可能已经把 `42` 写成 `WA`，但是 Worker 等不到 `204`。Worker 可以用相同的 `submissionId`、`claimToken` 和 `WA` 再发一次。上一轮的 Core 会识别「同一领取、同一终态」并再次返回 `204`。换一个终态或用旧的领取凭证回报，Core 会返回 `409`。因此重试循环里只重发回报，整个 Docker 评测只执行一次。

| 回报结果 | 这里怎么处理 |
| --- | --- |
| `204` | 已确认结果，继续轮询 |
| 网络 I/O 失败或 `5xx` | 最多发送三次，两次等待分别为 1 秒和 2 秒 |
| `401` / `403` | 停止本次回报，检查配置的令牌和调用权限 |
| `404` / `409` | 停止本次回报，通过提交 ID 核对记录是否存在、是否过期，或是否已经写入其他结果 |
| 三次都未获确认 | 记一条未确认日志，下一轮继续轮询。可以在 Core 查询最终状态 |

这里的重试结果保存在 Worker 进程内。进程退出或重试耗尽后，仍为 `RUNNING` 的记录交给 Core 的过期处理。Core 已经提交的结果则仍可以在浏览器里查到。日志只记提交 ID、状态和异常类型，排查时可以按 ID 串起领取和回报。

## 七、按顺序联调

### 1. 先证明 Core 能单独工作

停掉旧的 `judge` Profile 进程。正常启动 Core `8080`、Gateway `8088` 和前端，保持新 Worker 也处于停止状态。通过前端提交一道已发布题目的 Java 解答，核对它进入 `PENDING`。选择一个你已经有正确解答的题，这条提交可以直接用于下面的真实判题验证。

本地沿用 `DockerRunner` 原有的容器标签。启动初始化会清理同一 Docker 引擎里所有带这类标签的容器，所以这个版本每个 Docker 引擎运行一个 Worker。这样旧进程退出后遗留的容器可以清掉，也能避免一个运行中的 Worker 清理另一个 Worker 正在使用的容器。

### 2. 启动真正执行判题的 Worker

在一个新的 PowerShell 终端里，从 `POJbackend/` 执行。确认 Docker Desktop 已启动。已有镜像时，`docker image inspect` 能直接确认本地缓存里有它。如果缺少镜像，先执行 `docker pull eclipse-temurin:21-jdk-jammy`。

```powershell
docker info --format '{{.OSType}}'
docker image inspect eclipse-temurin:21-jdk-jammy --format '{{.Id}}'
```

第一条应显示 `linux`。接着启动应用。下面按上一轮的 `POJ_JUDGE_SERVICE_TOKEN=...` 格式读取 Core 的 `.env`，只把匹配到的值放进当前终端的环境变量。

```powershell
$judgeTokenLine = Get-Content -LiteralPath '.\poj-core\.env' |
    Where-Object { $_ -match '^POJ_JUDGE_SERVICE_TOKEN=' } |
    Select-Object -First 1
$judgeServiceToken = $judgeTokenLine -replace '^POJ_JUDGE_SERVICE_TOKEN=', ''
if ([string]::IsNullOrWhiteSpace($judgeServiceToken)) {
    throw 'POJbackend/poj-core/.env 里的 POJ_JUDGE_SERVICE_TOKEN 为空或缺失'
}

$env:POJ_JUDGE_SERVICE_TOKEN = $judgeServiceToken
$env:POJ_JUDGE_FAKE = 'false'
Push-Location -LiteralPath '.\poj-judge'
try {
    mvn spring-boot:run
} finally {
    Pop-Location
    Remove-Item Env:\POJ_JUDGE_SERVICE_TOKEN -ErrorAction SilentlyContinue
    Remove-Item Env:\POJ_JUDGE_FAKE -ErrorAction SilentlyContinue
    Remove-Variable judgeTokenLine, judgeServiceToken -ErrorAction SilentlyContinue
}
```

观察终端，应该出现同一个提交 ID 的 `Claimed submission …` 和 `Reported submission … as AC`。在前端详情或「我的提交」里核对 `AC`。`RUNNING` 很短时前端可能直接从 `PENDING` 刷到 `AC`，这时用 Worker 两条日志和前端结果就能核对。再提交一个能正常编译、但对选定题目会给出错误答案的解答，核对 `WA`。这两次足以覆盖真实的领取、Docker 评测、回报和用户查进度。

只想隔离 HTTP 问题时，可以对单独的开发测试提交把启动命令里的 `POJ_JUDGE_FAKE` 暂时改成 `true`。假判模式会领取真实排队记录并回报 `AC`，因此先确认开发数据库里只排了你准备用来联调的提交。真实评测再用 `false` 启动。

常见问题可以按日志定位。

| 看到的现象 | 先看哪里 |
| --- | --- |
| `Claim failed (HTTP 401)` | Core 和 Worker 的服务令牌是否一致。若刚改 Core 的 `.env`，重启 Core |
| 连接错误或领取 `404` | 确认 Core 已启动，`POJ_CORE_BASE_URL` 指向 `8080`，检查内部路由是否匹配 |
| Docker 初始化报错，提交仍是 `PENDING` | 用同一终端执行 `docker info`，确认 CLI 能连到 Linux 引擎 |
| 领到后回报 `SYSTEM_ERROR` | 检查镜像、Docker 工作目录的挂载权限、判题限制与测试数据 |
| Worker 收到 `409` | 用提交 ID 检查 Core 记录和领取时间。Core 已拒绝这次写入 |

## 八、联调成功后移除 Core 的旧启动入口

新 Worker 已能独立评测后，再清理迁移时留下的旧文件。路径从 `POJbackend/poj-core/` 算起。

- 从 `src/main/java/com/persimmon/pojbackend/judge/` 删除旧的 `JudgeWorker.java`、`DockerJavaJudge.java` 和 `DockerRunner.java`。`JudgeVerdict.java` 仍在 Core 的请求 DTO 和内部服务中使用。
- 删除旧 `src/main/java/com/persimmon/pojbackend/config/JudgeConfig.java` 和 `src/main/resources/application-judge.yml`。IDE 里的旧 `judge` Profile 启动配置可以停用。
- 检查 `SubmissionMapper` 的旧 `nextPendingId()`、`claim(id)` 和 `finish(id, status)` 是否已无调用，再删除这三个旧方法。保留 `nextPendingIdForUpdate()`、`claimForWorker(...)`、`finishWorkerClaim(...)` 和 `recoverExpired()`，它们服务于两个 HTTP 接口。

最后重启 Core 和 `poj-judge`，走一遍提交到结果的流程。以后只启动 Core 时，任务在数据库里排队。启动 `poj-judge` 后，Worker 通过两个内部 HTTP 接口消化积压，前端仍从原有入口读取提交状态。
