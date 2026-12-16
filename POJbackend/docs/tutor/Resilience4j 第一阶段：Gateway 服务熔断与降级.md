# Resilience4j 第一阶段：在 Gateway 实现服务熔断与降级

上一轮你看到了一个现象：Core B 已经退出，Gateway 仍可能从本地实例列表里选中它。如果 Core 整体出现故障，用户持续刷新页面，网关还会不断尝试访问下游。这次给 `poj-api` 路由加一个熔断器，让 Gateway 能够记录调用结果、暂时停止转发，并在一段时间后尝试恢复。

**实验目标是亲眼区分两种 503。** 第一次可能是 Gateway 真的访问了 Core，遇到失败后返回降级响应。另一次可能是熔断器已经打开，Gateway 直接返回相同的响应，Core 完全没有收到这次请求。我们会同时看 Gateway 的状态和 Core 的日志来判断。

所有后端命令从 `POJbackend/` 执行。先用一个 Core 实例做可重复的实验，再回到上一轮的双实例场景。只需 Eureka、Core、Gateway 和原来的 MySQL。实验期间先停掉前端自动轮询、Judge 和多余的 Core 实例，减少干扰。

## 一、这次增加的组件负责什么

```mermaid
flowchart TD
    A[浏览器或 PowerShell] --> B[Gateway 8088 匹配 /api/**]
    B --> C{coreApi 是否允许调用}
    C -->|允许| D[LoadBalancer 选择 poj-core 实例]
    D --> E[向 Core 发 HTTP 请求]
    E -->|正常响应或普通 4xx| F[把原响应返回给调用方]
    E -->|指定的 5xx 或调用异常、超时| G[记录失败]
    D -->|没有可用实例| G
    G --> H[Gateway 内部降级处理器]
    C -->|拒绝| H
    H --> I[HTTP 503 和 JSON 错误信息]
```

- **服务发现**回答现在有哪些 Core 实例。Eureka 客户端维护本地实例列表。
- **负载均衡**回答这次请求交给哪个实例。Gateway 的 `lb://poj-core` 路由已经具备这项能力。
- **熔断**根据近期的调用结果决定是否继续尝试。调用被拒绝时，省下了选择实例、建立连接和等待响应的开销。
- **降级**给失败或被拒绝的请求一个明确、可处理的结果。题库暂时无法访问时返回 503。提交代码时也返回 503，不能凭空生成提交 ID 或判题结果。
- **超时限制**规定这次受保护的调用最多等多久。它既能让当前请求及时返回，也能为熔断器提供一次失败记录。

这里有一个重要的设计取舍。我们先让整条 `/api/**` 路由共用名为 `coreApi` 的熔断器。它的统计范围覆盖登录、题目、提交等接口，以及这条路由背后的所有 Core 实例。假如只有提交接口故障，其他接口也可能一起被短路。先用这个简单设计看清原理，最后一节再讨论如何缩小影响范围。

Judge 直接调用 Core 的 `/internal/judge/**`，这些请求绕过 Gateway。网关熔断时，Judge 仍然会按自己的发现和重试逻辑工作。

## 二、先理解三个状态，再看参数

| 状态 | Gateway 会做什么 | 何时离开这个状态 |
| --- | --- | --- |
| CLOSED，关闭 | 放行调用，记录最近一段窗口中的成功和失败 | 样本数足够且失败率达到阈值时进入 OPEN |
| OPEN，打开 | 暂时拒绝受保护的调用，直接降级 | 等待期结束后，由下一次调用触发 HALF_OPEN |
| HALF_OPEN，半开 | 限量放行真实请求作为探测 | 根据探测结果决定回到 CLOSED 或重新 OPEN |

“关闭”指熔断开关处于闭合状态，请求能通过。记住电路里闭合时可以通电，就容易理解这组命名。

实验使用按次数统计的滑动窗口。最近 4 次调用中至少收集到 4 个结果，失败率达到 50% 就打开熔断器。打开后等待 15 秒，半开时允许 2 次探测。下面假设从空窗口开始，所有请求依次完成。

| 次序 | 实际结果 | 此时发生什么 |
| --- | --- | --- |
| 1 | 成功 | 1 个样本，继续放行 |
| 2 | 成功 | 2 个样本，继续放行 |
| 3 | 失败 | 当前请求降级，只有 3 个样本，仍为 CLOSED |
| 4 | 失败 | 2 ÷ 4 = 50%，进入 OPEN，当前请求也降级 |
| 5 | 等待期内再次访问 | 直接拒绝，Core 收不到请求 |
| 6 | 等待期过后探测成功 | 进入 HALF_OPEN，已完成 1 次探测 |
| 7 | 第二次探测成功 | 失败率为 0%，回到 CLOSED，重新统计 |

如果半开时一次成功、一次失败，失败率正好是 50%，又会进入 OPEN。被拒绝的请求单独计数，不进入已执行调用的失败率分母。窗口大小决定保留多少个近期结果，不限制同时能有多少个并发请求。[Resilience4j 的状态机和滑动窗口](https://resilience4j.readme.io/docs/circuitbreaker)

这组数值为了让你用几次请求就能观察状态变化。平时的业务阈值需要结合流量、正常耗时和可接受的失败率重新选取。

## 三、给 Gateway 加入熔断器

### 1. 在 `poj-gateway/pom.xml` 追加一个依赖

你已经导入 Spring Cloud 2026.0.0 BOM，并使用 Spring Boot 4.2.0 和 Gateway Server WebFlux。在普通 `<dependencies>` 中，紧接着现有的 LoadBalancer 依赖放入下面这项。

```xml
<!-- Gateway 基于 WebFlux，使用支持 Reactor 的 Resilience4j 实现。 -->
<dependency>
    <groupId>org.springframework.cloud</groupId>
    <artifactId>spring-cloud-starter-circuitbreaker-reactor-resilience4j</artifactId>
</dependency>
```

刷新 IDEA 的 Maven 项目。这里有三层协作。Gateway 的 `CircuitBreaker` 过滤器把路由调用交给 Spring Cloud CircuitBreaker 提供的统一接口，底层 Resilience4j 负责计数和状态转换。Gateway 使用 WebFlux，选带 `reactor` 的 starter。版本由已有 BOM 管理。[Gateway 5.1 的 CircuitBreaker 过滤器](https://docs.spring.io/spring-cloud-gateway/reference/spring-cloud-gateway-server-webflux/gatewayfilter-factories/circuitbreaker-filter-factory.html)

### 2. 完整替换 `poj-gateway/src/main/resources/application.yml`

```yaml
server:
  address: 127.0.0.1
  port: 8088

spring:
  application:
    name: poj-gateway
  cloud:
    gateway:
      server:
        webflux:
          routes:
            - id: poj-api
              uri: lb://poj-core
              predicates:
                - Path=/api/**
              filters:
                - name: CircuitBreaker
                  args:
                    name: coreApi
                    fallbackUri: forward:/fallback/core
                    statusCodes:
                      - "500"
                      - "502"
                      - "503"
                      - "504"

eureka:
  client:
    register-with-eureka: false
    fetch-registry: true
    service-url:
      defaultZone: http://127.0.0.1:8761/eureka/

resilience4j:
  circuitbreaker:
    instances:
      coreApi:
        slidingWindowType: COUNT_BASED
        slidingWindowSize: 4
        minimumNumberOfCalls: 4
        failureRateThreshold: 50
        waitDurationInOpenState: 15s
        permittedNumberOfCallsInHalfOpenState: 2
        automaticTransitionFromOpenToHalfOpenEnabled: false
  timelimiter:
    instances:
      coreApi:
        timeoutDuration: 3s
```

重点核对下面四处。

1. `filters` 和 `predicates` 同级，过滤器只绑定在 `poj-api` 这条路由上。第一个 `name: CircuitBreaker` 选择过滤器工厂，`args.name: coreApi` 给熔断器命名。下面的 `circuitbreaker.instances.coreApi` 和 `timelimiter.instances.coreApi` 用同一个名称找到对应配置。
2. `fallbackUri: forward:/fallback/core` 表示在 Gateway 内部转发给本地处理器。路径放在 `/api/**` 之外，避免再次匹配同一条业务路由。浏览器仍然只发一次请求，也无需跟随 302 重定向。
3. `statusCodes` 显式把这四类 HTTP 响应转为熔断器能识别的失败。一次 HTTP 请求即使返回 500，也可能在网络层正常完成。配置状态码后，过滤器会把匹配的响应转换为异常。连接失败、找不到服务实例等本身就以异常结束的调用，同样可以触发降级。[Gateway 过滤器实现](https://github.com/spring-cloud/spring-cloud-gateway/blob/v5.1.0/spring-cloud-gateway-server-webflux/src/main/java/org/springframework/cloud/gateway/filter/factory/SpringCloudCircuitBreakerFilterFactory.java)
4. `timeoutDuration: 3s` 限制网关等待这次受保护调用的时间。慢请求达到限制时会触发超时降级。这个时间与 Judge 里每个测试用例的运行时限相互独立。用户提交成功后，Core 已经返回提交 ID，Docker 评测在后续异步进行。[Spring Cloud CircuitBreaker 属性配置](https://docs.spring.io/spring-cloud-circuitbreaker/reference/spring-cloud-circuitbreaker-resilience4j/circuit-breaker-properties-configuration.html)

为什么没有把 401、403、404 都写进去？令牌过期、权限不足、题目不存在都可能产生这些状态码。Core 已经正常完成了相应的业务判断，前端还要使用原始状态码。此配置下，这些正常返回的 HTTP 响应会作为熔断器的成功样本进入窗口。熔断器处于 OPEN 时，请求会在到达 Core 前被拒绝，此时就可能直接得到 503。

## 四、实现本地降级响应

新建 `poj-gateway/src/main/java/com/persimmon/pojgateway/controller/CoreFallbackController.java`。

```java
package com.persimmon.pojgateway.controller;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import java.util.Map;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;

@RestController
public class CoreFallbackController {

    // 内部转发保留原始 HTTP 方法，GET、POST、PUT 都要能进入这里。
    @RequestMapping("/fallback/core")
    public ResponseEntity<Map<String, String>> fallback(ServerWebExchange exchange) {
        Throwable failure = exchange.getAttribute(
                ServerWebExchangeUtils.CIRCUITBREAKER_EXECUTION_EXCEPTION_ATTR);

        // 已被拒绝的请求和真正尝试过的失败调用，便于在实验中区分。
        String reason = failure instanceof CallNotPermittedException
                ? "NOT_PERMITTED" : "CALL_FAILED";

        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore())
                .header("X-POJ-Fallback", reason)
                .body(Map.of(
                        "code", "CORE_UNAVAILABLE",
                        "message", "服务暂时不可用。如刚刚提交了代码，请稍后查看我的提交。"));
    }
}
```

这里用的是 WebFlux 的 `ServerWebExchange`。Gateway 触发本地转发时，会在当前请求的属性里放入导致降级的异常。处理器只返回通用错误码、消息和实验分类。响应里不会包含堆栈、内部地址、令牌或提交代码。

| 响应头 | 在经过这条熔断路由的请求中代表什么 |
| --- | --- |
| `X-POJ-Fallback: CALL_FAILED` | 这次调用被允许执行，但遇到异常、超时或指定的错误状态。也可能还没选到可用实例 |
| `X-POJ-Fallback: NOT_PERMITTED` | 熔断器拒绝调用，例如处在 OPEN，或 HALF_OPEN 的探测名额已用完 |

直接访问 `/fallback/core` 只能验证 Controller 能返回响应。后面的实验都从 `/api/**` 发起，才能验证熔断器有没有参与。状态以第五节的查询结果为准。

**为什么要返回 503？** 当前 `POJfrontend/src/api/http.ts` 会对非成功响应抛出 `ApiError`，遇到带令牌的 401 才触发登录失效处理。503 因此会沿用已有错误流程。前端目前只提取状态码，JSON 中的中文提示可以在 Network 或 PowerShell 里查看。如果降级时返回 200，前端就可能把错误 JSON 当成题目分页数据或提交 ID 来解析。

还有一个容易忽略的情况。Gateway 等待超时时，Core 可能已经将提交写入数据库。即使网关取消了等待，数据库事务也可能已经提交。这里不给 POST 提交配置自动重试，用户应先查看「我的提交」确认有没有记录，再决定是否重新提交。Judge 对同一份结果的幂等回报，不能替代创建新提交时的防重复机制。

## 五、加两个只在实验模式启用的观察点

为了让每次请求都可控，本轮使用 `cb-lab` Profile。一个观察点在 Gateway，用来读取本地熔断器状态。另一个在 Core，提供受 JWT 保护的可控响应。做完实验按默认配置重启，两处实验接口就会关闭。

### 1. Gateway 读取熔断器状态

新建 `poj-gateway/src/main/java/com/persimmon/pojgateway/controller/CircuitLabController.java`。

```java
package com.persimmon.pojgateway.controller;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("cb-lab")
public class CircuitLabController {
    private final CircuitBreakerRegistry registry;

    public CircuitLabController(CircuitBreakerRegistry registry) {
        this.registry = registry;
    }

    @GetMapping("/lab/core-circuit")
    public Map<String, Object> state() {
        // find 只查现有实例，避免观察接口提前创建一个使用默认参数的熔断器。
        CircuitBreaker breaker = registry.find("coreApi").orElse(null);
        if (breaker == null) {
            return Map.of("state", "NOT_CREATED");
        }

        CircuitBreaker.Metrics metrics = breaker.getMetrics();
        return Map.of(
                "state", breaker.getState().name(),
                "buffered", metrics.getNumberOfBufferedCalls(),
                "failed", metrics.getNumberOfFailedCalls(),
                "failureRate", metrics.getFailureRate(),
                "rejected", metrics.getNumberOfNotPermittedCalls());
    }
}
```

这个路径是 `/lab/core-circuit`，由 Gateway 本地响应。查询状态时不会经过 `/api/**`，所以可以多次观察而不改变实验样本。这里的 Registry 是 Resilience4j 在 Gateway 进程里管理熔断器的对象，和 Eureka 存储服务地址的注册表各有用途。

读指标时注意三点。首次业务请求前可能看到 `NOT_CREATED`。样本不足时 `failureRate` 可能为 -1，表示暂时无法计算。计数随窗口和状态切换而变化，尤其是 `rejected`，应在 OPEN 期间观察，不能当作进程启动以来的累计值。

### 2. Core 提供正常、失败和慢响应

新建 `poj-core/src/main/java/com/persimmon/pojbackend/controller/CircuitLabController.java`。它和上一个文件分别位于两个 Maven 模块，注意包名。

```java
package com.persimmon.pojbackend.controller;

import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("cb-lab")
public class CircuitLabController {
    private static final Logger log = LoggerFactory.getLogger(CircuitLabController.class);

    @GetMapping("/api/lab/circuit/{mode}")
    public ResponseEntity<Map<String, String>> probe(@PathVariable("mode") String mode)
            throws InterruptedException {
        log.info("Core received circuit lab request: {}", mode);
        return switch (mode) {
            case "ok" -> ResponseEntity.ok(Map.of("result", "ok"));
            case "fail" -> ResponseEntity.status(500).body(Map.of("result", "failed"));
            case "slow" -> {
                // 本地实验专用。Core 是 Spring MVC，故意占用当前请求线程 5 秒。
                Thread.sleep(5000);
                yield ResponseEntity.ok(Map.of("result", "slow"));
            }
            default -> ResponseEntity.badRequest().body(Map.of("result", "unknown mode"));
        };
    }
}
```

`ok` 返回 200，`fail` 返回真实的 HTTP 500，`slow` 等待 5 秒。固定延迟只放在实验用的 Core MVC 控制器里。Gateway 的 WebFlux 事件循环需要服务许多请求，在上面阻塞等待会干扰其他请求和整个实验。

沿用 Core 现有的 JWT 认证规则，测试路径需要登录。我们只发少量串行 GET，不修改题库、用户或提交记录。

## 六、启动与准备

在 IDEA 刷新 Maven 后，先从 `POJbackend/` 编译两个模块。第一次需要下载新依赖。

```powershell
mvn -pl "poj-core,poj-gateway" compile
```

分别在三个终端启动服务。已运行的 Eureka 可以直接复用。若之前的 Core 或 Gateway 还在运行，先正常关闭原进程，避免端口重复。

```powershell
# 终端 1
mvn -pl poj-eureka spring-boot:run

# 终端 2
mvn -pl poj-core spring-boot:run "-Dspring-boot.run.profiles=cb-lab"

# 终端 3
mvn -pl poj-gateway spring-boot:run "-Dspring-boot.run.profiles=cb-lab"
```

检查 Core 和 Gateway 的启动日志中都出现 `cb-lab`。在 [Eureka 页面](http://127.0.0.1:8761/) 确认只有一个 `POJ-CORE` 实例，端口为 8080。等待 Gateway 拉取到它。打开 [Gateway 状态接口](http://127.0.0.1:8088/lab/core-circuit) 确认观察点可用。

再开一个 Windows PowerShell 5.1 或 PowerShell 7 观察窗口。这个窗口从登录到结束保持打开。可用 `$PSVersionTable.PSVersion` 查看版本。

### 1. 从 Core 直连登录一次

这次特意从 8080 登录，让登录请求绕过 Gateway 的统计窗口。后续所有探测都走 8088。

```powershell
$gateway = 'http://127.0.0.1:8088'
$credential = Get-Credential -Message '输入本地 POJ 测试账号和密码'
try {
    $loginBody = @{
        username = $credential.UserName
        password = $credential.GetNetworkCredential().Password
    } | ConvertTo-Json -Compress
    $login = Invoke-RestMethod -Method Post -Uri 'http://127.0.0.1:8080/api/auth/login' -ContentType 'application/json; charset=utf-8' -Body ([Text.Encoding]::UTF8.GetBytes($loginBody))
    if ([string]::IsNullOrWhiteSpace($login.accessToken)) {
        throw '登录响应缺少 accessToken'
    }
    $authHeaders = @{ Authorization = "Bearer $($login.accessToken)" }
} finally {
    Remove-Variable credential, loginBody, login -ErrorAction SilentlyContinue
}
```

### 2. 定义三个实验函数

在同一窗口整段执行。如果之前已登录且 `$authHeaders` 中的令牌仍有效，直接从这里继续。`finally` 已清理登录用的临时变量，看到 `$credential` 和 `$loginBody` 为空是正常的。

PowerShell 7 支持 `-SkipHttpErrorCheck`，可以直接读取 401、503 等响应。Windows PowerShell 5.1 遇到这些状态码会抛出异常，下面的辅助函数从异常里提取实际响应。若连 HTTP 响应都没收到，就继续抛出原始错误，避免后续访问空的响应头。[微软的参数说明](https://learn.microsoft.com/en-us/powershell/module/microsoft.powershell.utility/invoke-webrequest?view=powershell-7.5#-skiphttperrorcheck)

```powershell
function Invoke-PojLabGet {
    param([string]$Uri, [hashtable]$Headers = @{})

    $options = @{
        Uri = $Uri
        Headers = $Headers
        TimeoutSec = 12
        ErrorAction = 'Stop'
        UseBasicParsing = $true
    }
    if ((Get-Command Invoke-WebRequest).Parameters.ContainsKey('SkipHttpErrorCheck')) {
        return Invoke-WebRequest @options -SkipHttpErrorCheck
    }

    try {
        return Invoke-WebRequest @options
    } catch [System.Net.WebException] {
        $response = $_.Exception.Response
        if ($null -eq $response) { throw }
        try {
            return [pscustomobject]@{
                StatusCode = [int]$response.StatusCode
                Headers = $response.Headers
            }
        } finally {
            $response.Close()
        }
    }
}

function Get-PojCircuitState {
    Invoke-RestMethod -Uri "$gateway/lab/core-circuit" -ErrorAction Stop
}

function Invoke-PojCircuitProbe {
    param(
        [Parameter(Mandatory)]
        [ValidateSet('ok', 'fail', 'slow', 'other')]
        [string]$Mode
    )

    $timer = [Diagnostics.Stopwatch]::StartNew()
    $reply = Invoke-PojLabGet -Uri "$gateway/api/lab/circuit/$Mode" -Headers $authHeaders
    $timer.Stop()
    $snapshot = Get-PojCircuitState
    [pscustomobject]@{
        Mode = $Mode
        HTTP = [int]$reply.StatusCode
        Fallback = $reply.Headers['X-POJ-Fallback'] -join ','
        Ms = $timer.ElapsedMilliseconds
        State = $snapshot.state
        Buffered = $snapshot.buffered
        Failed = $snapshot.failed
        Rate = $snapshot.failureRate
        Rejected = $snapshot.rejected
    }
}
```

每次调用函数会产生一次业务探测和一次本地状态查询。计时只包含业务探测。请把每组命令整段执行，尤其注意 OPEN 的 15 秒等待期。若看到 401，先重新登录。若正常请求也返回 503，先确认 Core 的 8080 和 Eureka 服务列表，再进行实验。

## 七、实验一：先降级，再熔断，最后恢复

### 第一步，连续成功四次

```powershell
1..4 | ForEach-Object { Invoke-PojCircuitProbe ok } | Format-Table -AutoSize
```

应连续得到四个 200，最后是 `CLOSED / Buffered=4 / Failed=0 / Rate=0`。先装满窗口可以清掉之前偶然请求对统计的影响。若之前已经进入 OPEN，先等 16 秒，连续两次成功探测使它恢复，再执行这一组。

### 第二步，连续两次失败，随后立刻请求一次正常接口

```powershell
'fail', 'fail', 'ok' | ForEach-Object { Invoke-PojCircuitProbe $_ } | Format-Table -AutoSize
```

预期结果如下。窗口是滑动的，每次新结果进入时，最老的一个结果离开。

| 请求 | 最近四次被放行的调用 | HTTP | Fallback | 请求完成后状态 |
| --- | --- | --- | --- | --- |
| 第一个 fail | 成、成、成、败 | 503 | CALL_FAILED | CLOSED，25% |
| 第二个 fail | 成、成、败、败 | 503 | CALL_FAILED | OPEN，50% |
| 紧接着的 ok | 窗口没有新增实际调用 | 503 | NOT_PERMITTED | OPEN |

对照 Core 控制台，能看到两个 `fail`，紧接着的那个 `ok` 没有进入 Controller。第一个 503 就是降级先于熔断出现的证据。第二次失败触发状态切换，这次请求本身已经执行过。第三个 503 才是熔断器直接拒绝的结果。

### 第三步，等待后分两次探测

```powershell
Start-Sleep -Seconds 16
Get-PojCircuitState
Invoke-PojCircuitProbe ok
Invoke-PojCircuitProbe ok
```

因为配置了 `automaticTransitionFromOpenToHalfOpenEnabled: false`，单纯等待并查询本地状态时，仍可能看到 OPEN。第一个真正通过路由的 `ok` 触发半开，成功返回 200 后通常能看到 HALF_OPEN。第二个探测也成功后进入 CLOSED。这两次都应该出现在 Core 日志中。

还可以在恢复后重新填满四次成功，再重复两次失败。等 16 秒后将两次探测改成 `ok` 和 `fail`，观察它为什么重新打开。继续做后面的实验前，按本节的恢复步骤让状态回到 CLOSED。

## 八、实验二：普通业务错误与超时

```powershell
1..4 | ForEach-Object { Invoke-PojCircuitProbe ok } | Format-Table -AutoSize
'other', 'slow', 'ok' | ForEach-Object { Invoke-PojCircuitProbe $_ } | Format-Table -AutoSize
```

- `other` 由 Core 返回 400。应该能看到原始 400，实验降级头为空，失败数仍是 0。
- `slow` 在 Core 里等待 5 秒，Gateway 的 TimeLimiter 大约在 3 秒时结束等待，返回 503 和 `CALL_FAILED`。窗口里只有一次失败，状态仍为 CLOSED。实际耗时会包含网络和调度开销。
- 随后的 `ok` 应成功。对照 Core 日志可以确认慢请求确实到达了下游。Gateway 提前返回，Core 的线程仍可能继续执行。

再直接看一次项目已有的认证行为。确保熔断器处于 CLOSED，以下请求故意省略 JWT。

```powershell
$reply = Invoke-PojLabGet -Uri "$gateway/api/auth/me"
$reply.StatusCode
Get-PojCircuitState
```

预期 401 原样返回，失败数不会因为这一条 401 增加。若你看到 503 且带 `NOT_PERMITTED`，先检查是否仍处于上一个实验的 OPEN 阶段。

## 九、实验三：真的停止 Core 会发生什么？

1. 保持 Gateway 和 Eureka 运行。先执行四次 `ok`，确认都是 200 且失败率为 0。
2. 在终端 2 按 Ctrl+C 正常关闭唯一的 Core。
3. 在观察窗口整段执行下方第一组命令。Gateway 可能还缓存旧地址，连接会失败。等注册表刷新后，也可能在选实例时发现列表为空。两种情况都能触发降级。
4. 用第六节原来的 `cb-lab` 命令重启 Core。等 8080 的健康检查和 Eureka 注册恢复，再做第二组探测。

```powershell
# 第一组，只在 Core 已停止时执行
1..3 | ForEach-Object { Invoke-PojCircuitProbe ok } | Format-Table -AutoSize
```

```powershell
# 第二组，Core 已重新注册后执行
Start-Sleep -Seconds 16
Invoke-PojCircuitProbe ok
Invoke-PojCircuitProbe ok
Get-PojCircuitState
```

Eureka 客户端和 Gateway 的实例缓存都有刷新延迟。若半开时仍然没有获取到新地址，探测会失败，熔断器可能再次打开。等待服务列表刷新后再重复第二组。这里有两个独立的时间条件，**熔断器允许试探**和**调用方已经发现健康实例**都满足，才能恢复正常请求。

回想上一轮两个实例同时在线的实验。假设 A 一切正常，B 每次都失败，固定轮询时最近 4 次有可能恰好 2 成 2 败。按本轮的共享配置，整个 `coreApi` 会打开，健康的 A 也会暂时接不到这条路由的新请求。熔断器按名字统计，Eureka 按实例管理注册信息。后续可以把查询和写入拆成独立路由并使用不同的熔断器名称，将不同业务的故障影响限制在更小的范围。按业务拆分仍不等于自动剔除故障实例。

## 十、实验结束与排查

在观察窗口执行 `Remove-Variable authHeaders -ErrorAction SilentlyContinue`，或关闭该窗口。正常停止两个带实验 Profile 的进程，按平时的方式分别启动它们。

```powershell
# 分别在两个终端执行
mvn -pl poj-core spring-boot:run
mvn -pl poj-gateway spring-boot:run
```

默认启动时，两个实验 Controller 都会关闭，Gateway 的熔断过滤器和降级处理器继续工作。**第三节的小窗口、50% 阈值和 3 秒超时仍会生效**，它们是本地教学参数。重启 Gateway 会清空该进程的统计状态。日常判题再按此前的方式启动 Docker Desktop 和 Judge。

| 遇到的现象 | 先检查哪里 |
| --- | --- |
| 找不到 `CircuitBreaker` 过滤器 | 确认 Reactor starter 加在 Gateway 的普通 dependencies，刷新 Maven 后重新启动 |
| 本地状态接口 404 | 检查 Gateway 是否启用 `cb-lab`，Controller 是否在 `com.persimmon.pojgateway` 子包下 |
| 业务探测 404 或 401 | 分别检查 Core 的实验 Profile 和登录令牌。确认参与实验的只有一个 Core |
| `fail` 收到原始 500 | 核对 `statusCodes` 是否位于该过滤器的 `args`，并确认访问了 8088 |
| 失败后收不到预期 JSON | 检查 `forward:/fallback/core` 和本地 Controller 路径是否匹配，确认使用 `@RequestMapping` 接受原请求方法 |
| 连续失败后状态和表格不一样 | 核对三个 `coreApi` 拼写，关闭后台刷新请求，检查状态后重新填满四次成功 |
| 接口刚恢复，用户仍收到 503 | 看降级头和本地状态区分拒绝与实际调用失败，再检查 Gateway 是否已刷新 Core 地址 |

完成后，用自己的话解释这三个观察结果：为什么第一次 503 时仍是 CLOSED，为什么 OPEN 期间访问正常接口却没有 Core 日志，以及为什么 Core 重启后有时还得等待一段时间。能解释清楚，就能把这次的熔断实验和前面学过的 Eureka 缓存、负载均衡联系起来。
