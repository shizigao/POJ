# Eureka 第二阶段：让 Judge 按服务名领取任务和回报结果

上一轮把 Core 换到 8090 后，Gateway 仍能加载题目列表，但 Judge 还在访问 8080。这次我们让 Judge 也从 Eureka 找到 Core。最后做同一个换端口实验，**让 Judge 全程运行，换端口后再提交一份代码，观察它成功领取并回报结果**。

所有命令都在 `POJbackend/` 目录执行。先停掉正在运行的 Judge，编辑以下五个文件，其中只有配置类需要新建。

| 文件 | 本轮改动 |
| --- | --- |
| `poj-judge/pom.xml` | 引入 Eureka 客户端和 LoadBalancer |
| `poj-judge/src/main/resources/application.yml` | 开启服务发现，使用逻辑服务名 |
| `poj-judge/src/main/java/com/persimmon/pojjudge/config/JudgeHttpConfig.java` | 新建带负载均衡能力的 HTTP 客户端构建器 |
| `poj-judge/src/main/java/com/persimmon/pojjudge/client/InternalJudgeClient.java` | 在构造函数中选择这个构建器 |
| `poj-judge/src/main/java/com/persimmon/pojjudge/judge/JudgeWorker.java` | 处理暂时找不到实例的情况 |

## 一、先看这次的请求究竟要发给谁

假设你提交了一份编号为 42 的代码。提交请求先通过 Gateway 到达 Core，Core 把它存成 PENDING。接着，两个独立的 HTTP 请求都由 Judge 主动发起。

```mermaid
sequenceDiagram
    participant E as Eureka :8761
    participant J as Judge
    participant C as Core :8090
    participant D as 本机 Docker
    C->>E: 注册 poj-core，公布 127.0.0.1:8090
    J->>E: 获取并定期刷新注册表
    E-->>J: 返回实例信息
    J->>J: 从本地候选实例里选择 Core
    J->>C: POST /internal/judge/tasks/claim
    C-->>J: 200，提交 42 的任务和 claimToken
    J->>D: 编译并执行用例
    D-->>J: 返回运行结果
    J->>J: 再为回报请求选择 Core 实例
    J->>C: PUT /internal/judge/tasks/42/result
    C-->>J: 204，回报已确认
```

Gateway 和 Judge 各有自己的 Eureka 客户端，各自拉取并缓存实例列表。浏览器仍走 Gateway 的 `/api/**`，Judge 在本进程里选好实例后直连 Core 的 `/internal/judge/**`。Eureka 提供地址信息，源码、测试用例、判题结果和服务令牌经由 Judge 与 Core 之间的 HTTP 连接传输。

你可能会问，Judge 配置了 `web-application-type: none`，还能用 Eureka 吗？可以。Judge 只需要主动发出请求，拉取注册表和调用 Core 都用不到本地监听端口。保持 `register-with-eureka: false`，管理页面只显示 Core 就符合这套设计。

## 二、把 Spring Cloud 依赖加到 Judge

打开 `poj-judge/pom.xml`。当前根 POM 负责聚合，各子模块直接继承 Spring Boot 4.2.0。Gateway 已经导入的 Spring Cloud 版本清单只在它自己的模块生效，Judge 也要导入。版本与第一阶段一致。

### 1. 用下面两块替换原来的 `<properties>...</properties>`

```xml
<properties>
    <java.version>21</java.version>
    <spring-cloud.version>2026.0.0</spring-cloud.version>
</properties>

<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>org.springframework.cloud</groupId>
            <artifactId>spring-cloud-dependencies</artifactId>
            <version>${spring-cloud.version}</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>
```

### 2. 在普通的 `<dependencies>` 中追加两项

找到 `spring-boot-starter-restclient` 那个依赖，在它的 `</dependency>` 后面加入以下内容，和原有的 RestClient、Lombok 依赖平级。

```xml
<!-- 从 Eureka 获取服务实例列表 -->
<dependency>
    <groupId>org.springframework.cloud</groupId>
    <artifactId>spring-cloud-starter-netflix-eureka-client</artifactId>
</dependency>

<!-- 在 Judge 进程内为每次 HTTP 调用选择服务实例 -->
<dependency>
    <groupId>org.springframework.cloud</groupId>
    <artifactId>spring-cloud-starter-loadbalancer</artifactId>
</dependency>
```

在 IDEA 的 Maven 面板刷新根项目。Judge 原有启动类已经包含 `@SpringBootApplication` 和 `@EnableScheduling`。Eureka 客户端会通过自动配置生效，定时器继续调用 `JudgeWorker.poll()`。[Spring Cloud Netflix 客户端说明](https://docs.spring.io/spring-cloud-netflix/reference/spring-cloud-netflix.html)

## 三、配置服务发现和目标服务名

完整替换 `poj-judge/src/main/resources/application.yml`。

```yaml
spring:
  application:
    name: poj-judge
  main:
    web-application-type: none
  config:
    import: "optional:file:../judge-local.properties"
  cloud:
    # Judge 只发现其他服务，跳过依赖 Web 服务器事件的自动注册组件。
    service-registry:
      auto-registration:
        enabled: false
    loadbalancer:
      # Eureka 已有本地缓存，减少额外的实例列表缓存。
      cache:
        enabled: false
      # 领取和回报的重试语义不同，由现有 Worker 分别处理。
      retry:
        enabled: false

eureka:
  client:
    register-with-eureka: false
    fetch-registry: true
    service-url:
      defaultZone: http://127.0.0.1:8761/eureka/

poj:
  judge:
    core-base-url: http://poj-core
    service-token: ${POJ_JUDGE_SERVICE_TOKEN}
    fake: ${POJ_JUDGE_FAKE:false}
    work-root: ${POJ_JUDGE_WORK_ROOT:./target/poj-judge-work}
    image: ${POJ_JUDGE_IMAGE:eclipse-temurin:21-jdk-jammy}
```

这里特意去掉了旧的 `${POJ_CORE_BASE_URL:http://127.0.0.1:8080}`。以前这个环境变量允许直接指定物理地址，接入负载均衡后，客户端会拿 URL 的主机部分当服务名查询。若继续传入旧 URL，就可能看到它在寻找名叫 `127.0.0.1` 的服务。还要检查 IDEA 的启动参数中是否有直接覆盖 `poj.judge.core-base-url` 的值。

这里有两个不同层次的注册开关。`eureka.client.register-with-eureka: false` 控制 Eureka 客户端是否向服务器登记自己。`spring.cloud.service-registry.auto-registration.enabled: false` 控制 Spring Cloud 是否创建自动注册组件。Judge 是非 Web 应用，当前依赖里缺少 `WebServerInitializedEvent`。只关第一个开关时，Spring 仍可能在启动期间检查 `EurekaAutoServiceRegistration` 的方法签名，进而触发 `NoClassDefFoundError`。两个开关都关闭后，`fetch-registry: true` 仍让 Judge 获取服务列表。[Spring Cloud Netflix 5.1.0 自动配置源码](https://github.com/spring-cloud/spring-cloud-netflix/blob/v5.1.0/spring-cloud-netflix-eureka-client/src/main/java/org/springframework/cloud/netflix/eureka/EurekaClientAutoConfiguration.java#L233)

注意三个地址的写法。

| 使用位置 | 值 | 谁来解释它 |
| --- | --- | --- |
| Eureka Client 的 `defaultZone` | `http://127.0.0.1:8761/eureka/` | 客户端用这个已知地址获取注册信息 |
| Gateway 的路由 URI | `lb://poj-core` | Gateway 的过滤器识别 `lb`，请求负载均衡器选实例 |
| Judge 的 RestClient 基础地址 | `http://poj-core` | HTTP 拦截器提取主机名 `poj-core`，再解析成具体地址 |

第一阶段 Core 的 `spring.application.name` 已经是 `poj-core`。这就是两个调用方要找的名字。配置里的 `cache.enabled: false` 仅关闭 Spring Cloud LoadBalancer 的额外缓存，Eureka 客户端仍然会周期性刷新自己的本地注册表。因此地址切换依然有延迟。[LoadBalancer 的缓存和重试配置](https://docs.spring.io/spring-cloud-commons/reference/spring-cloud-commons/loadbalancer.html)

## 四、给 RestClient 加上按服务名选实例的能力

### 1. 新建 `config/JudgeHttpConfig.java`

完整路径为 `poj-judge/src/main/java/com/persimmon/pojjudge/config/JudgeHttpConfig.java`。把它放在启动类所在包的子包中，Spring 就能扫描到。

```java
package com.persimmon.pojjudge.config;

import org.springframework.boot.restclient.autoconfigure.RestClientBuilderConfigurer;
import org.springframework.cloud.client.loadbalancer.LoadBalanced;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

@Configuration(proxyBeanMethods = false)
public class JudgeHttpConfig {

    @Bean
    @LoadBalanced
    RestClient.Builder judgeRestClientBuilder(RestClientBuilderConfigurer configurer) {
        // 先应用 Spring Boot 的客户端默认配置，再由 Spring Cloud 加入负载均衡拦截器。
        return configurer.configure(RestClient.builder());
    }
}
```

把这几行拆开看。

1. `RestClient.Builder` 用来组装客户端。Boot 4.2 的 `RestClientBuilderConfigurer` 会把 Boot 管理的默认配置应用到我们自己创建的 Builder 上，沿用原来的 HTTP 消息转换等支持。
2. `@Bean` 让 Spring 管理这个 Builder，`@LoadBalanced` 标记它需要负载均衡能力。Spring Cloud 对这个 Bean 进行后处理，加入处理服务名的请求拦截器。
3. `InternalJudgeClient` 再用它设置基础地址、超时和服务令牌，最后调用 `build()`。这个客户端可以长期复用。**每次发请求时才选目标实例**，创建客户端时无需把 Core 当前的端口记下来。

目前 Judge 只有一个业务客户端使用这个 Builder。以后如果要调用普通外部网址，可以额外定义一个普通 Builder，让两种客户端分别使用对应的构建器。[Spring Cloud 对 RestClient 的官方配置示例](https://docs.spring.io/spring-cloud-commons/reference/spring-cloud-commons/common-abstractions.html)

### 2. 修改 `client/InternalJudgeClient.java`

新增这一条 import。

```java
import org.springframework.cloud.client.loadbalancer.LoadBalanced;
```

构造函数的第一个参数由 `RestClient.Builder builder` 改为 `@LoadBalanced RestClient.Builder builder`。下面给出改完的整个构造函数，可以直接替换旧构造函数。

```java
public InternalJudgeClient(
        @LoadBalanced RestClient.Builder builder,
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
```

两个位置的 `@LoadBalanced` 分工不同。声明 Bean 时的注解让 Spring Cloud 找到需要处理的 Builder，构造参数上的注解帮助 Spring 选中带这个标记的 Bean。只在参数上添加注解、漏掉上一节的 Bean，就可能出现找不到匹配构建器的启动错误。

沿用现有的 `claim()` 和 `report()`。以领取为例，跟踪一次请求真正发出前的变化。

```text
baseUrl                  http://poj-core
.uri(...) 拼接后          http://poj-core/internal/judge/tasks/claim
拦截器取出服务名           poj-core
LoadBalancer 选择实例    127.0.0.1:8090
底层 HTTP 客户端访问      http://127.0.0.1:8090/internal/judge/tasks/claim
```

拦截器在底层网络连接之前工作。你在构造函数中指定的 JDK 请求工厂仍负责实际连接和读取响应。原先的 2 秒连接超时、5 秒读取超时约束这次 HTTP 通信，Docker 评测仍用题目自己的时间限制。只改 YAML 而遗漏拦截器时，普通 HTTP 客户端会尝试通过系统域名解析寻找 `poj-core`，通常就会遇到 `UnknownHostException`。

## 五、处理注册表暂时没有可用实例的情况

换端口时，Worker 可能碰到两种故障。

- 列表里还有旧实例，Judge 尝试连接已经关闭的 8080。此时可能发生网络 I/O 异常，已有的 `ResourceAccessException` 分支可以处理。
- 列表已经清空，新实例尚未同步过来。Spring Cloud 5.1.0 的阻塞式 LoadBalancer 在选不到实例时可能抛出 `IllegalStateException`。此时请求还没有送到 Core，因而也没有可供 Judge 读取的 HTTP 状态码。[BlockingLoadBalancerClient 5.1.0 源码](https://github.com/spring-cloud/spring-cloud-commons/blob/v5.1.0/spring-cloud-loadbalancer/src/main/java/org/springframework/cloud/loadbalancer/blocking/client/BlockingLoadBalancerClient.java)

你现在的 Worker 只在回报时对网络故障和 5xx 做有限重试。为了让「暂时选不到实例」走同一条路径，把处理范围限定在两次 HTTP 调用上，避免把 Docker 初始化、判题程序里的其他状态异常一起吞掉。

### 1. 调整 `JudgeWorker.poll()` 中的领取调用

打开 `poj-judge/src/main/java/com/persimmon/pojjudge/judge/JudgeWorker.java`。找到 `JudgeTask task = core.claim();`，只用下面这段替换这一行。原来的 `if (task == null)` 及后续判题代码保留。

```java
JudgeTask task;
try {
    task = core.claim();
} catch (IllegalStateException ex) {
    // 选实例失败时，结束本轮，让下一轮重新查询当前可用的实例。
    log.warn("Claim could not proceed: {}", ex.getMessage());
    return;
}
```

`IllegalStateException` 是通用的状态异常。这里将捕获范围缩小到 `core.claim()`，并记录异常消息，方便区分无实例与其他客户端状态问题。当前 `@Scheduled(fixedDelay = 1000)` 会在本轮结束约一秒后再次轮询。每次轮询都用当时的本地服务列表，刷新注册表有自己的周期。

### 2. 调整 `reportWithRetry()` 的回报分支

在同一个文件里找到回报方法中的这一段。

```java
} catch (ResourceAccessException ex) {
    log.warn("Report attempt {} for submission {} failed due to a network error",
            attempt, submissionId);
```

用下面的内容替换它，后面的 `catch (RestClientResponseException ex)`、延时和最多三次尝试的循环继续沿用。

```java
} catch (IllegalStateException ex) {
    // 这次可能还没选到可用实例，复用已有的次数限制和等待逻辑。
    log.warn("Report attempt {} for submission {} could not proceed: {}",
            attempt, submissionId, ex.getMessage());
} catch (ResourceAccessException ex) {
    log.warn("Report attempt {} for submission {} failed due to a network error",
            attempt, submissionId);
```

这两处代码都使用 `java.lang.IllegalStateException`，Java 默认导入该类。日志中只需记录异常信息和提交 ID，避免输出整个任务、请求头或服务令牌。

### 3. 为什么领取和回报的重试策略不同？

想象 Core 已经写入数据库，但 HTTP 响应丢失了。

| 调用 | Core 可能已经做了什么 | Judge 下一步怎么做 |
| --- | --- | --- |
| POST 领取 | 把提交 42 改成 RUNNING，生成了一次领取凭证 | 结束本轮。下一次轮询可能领到别的提交，无法靠再次 POST 找回 42 |
| PUT 回报 | 把提交 42 写成 AC，但 204 没有到达 Judge | 用相同 ID、相同 claimToken 和相同 AC 再次回报，Core 会识别重复成功 |

因此本轮显式关闭负载均衡层的自动重试，应用层根据操作语义决定如何处理。Judge 的回报最多尝试三次，等待分别为 1 秒和 2 秒。这个窗口可能短于一次注册信息刷新，长时间不可用时仍会出现回报未确认。Core 现有的 `recoverExpired()` 会在后续领取请求到来时，把超过 20 分钟且仍处于 RUNNING 的记录收尾为 SYSTEM_ERROR。换端口实验要等上一份任务完成后再停止 Core。

还有个值得注意的细节。领取和回报分别选实例。以后有两个 Core 时，A 可能负责领取、B 负责处理回报。只要它们使用同一份提交数据库和服务令牌，B 就可以从数据库验证本次领取凭证。服务名解决地址查找，服务令牌验证调用者，`claimToken` 标识这一次领取。三者分别解决不同问题。

## 六、用真实判题验证 8080 → 8090

### 1. 先在默认端口跑通一次

启动本机 MySQL 和 Docker Desktop，确保之前使用的 Java 判题镜像可用。确认 `POJ_JUDGE_FAKE` 关闭。先在 `POJbackend/` 编译一次 Judge。

```powershell
mvn -pl poj-judge compile
```

按下面顺序启动，每条启动命令占用独立终端。已运行的 Eureka 和 Gateway 可以继续使用。

```powershell
# 终端 1
mvn -pl poj-eureka spring-boot:run

# 终端 2
mvn -pl poj-core spring-boot:run

# 终端 3
mvn -pl poj-gateway spring-boot:run

# 终端 4
mvn -pl poj-judge spring-boot:run
```

在 [Eureka 管理页面](http://127.0.0.1:8761/) 确认 `POJ-CORE` 的 8080 实例已注册。Judge 自动从模块上一级的 `judge-local.properties` 读取服务令牌。若从 IDEA 直接启动 Judge，把工作目录设为 `POJbackend/poj-judge`。

从 `POJfrontend/` 运行 `npm run dev`，登录后提交一道熟悉题目的正确解答。对照 Judge 终端中同一个提交 ID 的两条日志和前端结果。下面的 42 只是示例。

```text
Claimed submission 42
Reported submission 42 as AC
```

### 2. 保持 Judge 运行，只重启 Core

确认刚才的任务已完成。只在终端 2 按 Ctrl+C 正常停止 Core，随后在这个终端执行以下命令。

```powershell
mvn -pl poj-core spring-boot:run "-Dspring-boot.run.arguments=--server.port=8090"
```

打开 [8090 的健康检查](http://127.0.0.1:8090/health)。再用下面的命令确认注册表里的端口。等旧实例退出、新实例显示 UP。

```powershell
$registry = Invoke-RestMethod -Uri 'http://127.0.0.1:8761/eureka/apps/POJ-CORE' -Headers @{ Accept = 'application/json' }
$registry.application.instance | Select-Object instanceId, status, ipAddr,
    @{ Name = 'port'; Expression = { $_.port.'$' } }
```

切换期间，Judge 可能暂时打印领取失败。如果旧地址很快被新地址替换，也可能没有明显警告。Gateway 和 Judge 是两个独立进程，刷新时刻可能不同，题目列表先恢复、Judge 稍后恢复也很正常。

### 3. 用第二份提交验证领取和回报

确认只有 8090 的 Core 在运行。保持原来的 Judge 终端，给同一题提交一份能编译但结果错误的代码，例如在 A+B 题里把正确答案加一再输出。检查下列三点。

- 前端获取到新的提交 ID，说明 Gateway 已经找到新 Core。
- 原来的 Judge 进程打印该 ID 的 `Claimed submission`，说明领取请求找到了新 Core。
- 同一进程打印 `Reported submission … as WA`，前端「我的提交」显示 WA，说明真实评测和结果写回都走通了。

用 WA 还有一个好处，若误开固定回报 AC 的假判开关，这次就会暴露出来。实验后如果想恢复默认端口，等任务结束再停止 8090 的 Core，按默认命令启动 Core 即可。Gateway 和 Judge 会跟着注册表更新。

## 七、按现象定位问题

| 现象 | 优先检查 |
| --- | --- |
| IDEA 找不到 `@LoadBalanced` | 刷新 Maven，核对 Judge 的普通 dependencies 和 BOM，确认导入的是 `org.springframework.cloud.client.loadbalancer.LoadBalanced` |
| 找不到 `RestClientBuilderConfigurer` | 这个项目用 Boot 4.2.0，检查上面配置类的 import 和原有的 `spring-boot-starter-restclient` |
| 启动时找不到带 `@LoadBalanced` 的 Builder | 检查配置类包名是否在 `com.persimmon.pojjudge` 下，工厂方法是否同时有 `@Bean` 和 `@LoadBalanced` |
| `UnknownHostException: poj-core` | 检查构造函数最后是否用注入的 `builder` 构建客户端。中途重新调用 `RestClient.builder()` 会绕过已配置的拦截器 |
| `No instances available for poj-core` 持续出现 | 先查 Eureka 的注册表，再查 Judge 的 `fetch-registry`、`defaultZone` 和服务名拼写 |
| `Claim failed (HTTP 401)` | 已经收到 HTTP 响应，检查两个进程的工作目录、共享令牌以及是否有旧环境变量覆盖本地文件 |
| 已经领取，最后却是 SYSTEM_ERROR | 查看 Judge 的 Docker 日志、镜像和工作目录。成功领取说明本次服务发现和领取鉴权已通过 |

完成后可以回想这个问题：为什么两个服务都能按名字找到 Core，却只有 Core 出现在注册中心列表里？理解「注册自己」和「拉取别人」这两个开关，就能解释你在页面上看到的结果。
