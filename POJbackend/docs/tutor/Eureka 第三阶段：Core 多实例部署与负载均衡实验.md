# Eureka 第三阶段：Core 多实例部署与负载均衡实验

上一轮把 Core 从 8080 换到 8090，验证了调用方可以找到新地址。这次让两个端口同时提供服务。**只登录一次，把同一个 JWT 连续发给 Gateway，看看哪个 Core 回答了每一次请求。** 接着观察 Judge 领取任务和回报结果时分别选中了谁，最后让一个实例下线，看看请求何时恢复稳定。

以下命令使用 Windows PowerShell 或 PowerShell 7。所有后端终端都从 `E:\Projects\POJ\POJbackend` 开始。准备一个已有的本地测试账号。第一组实验只读用户信息，第二组才需要 Docker 和前端。

## 一、为什么一份代码可以启动两个 Core？

```mermaid
flowchart LR
    B[浏览器或 PowerShell] --> G[Gateway 8088]
    G --> A[Core A 8080]
    G --> C[Core B 8090]
    J[Judge] --> A
    J --> C
    A --> M[(同一个 MySQL)]
    C --> M
    A -.注册与续约.-> E[Eureka 8761]
    C -.注册与续约.-> E
    G -.拉取列表.-> E
    J -.拉取列表.-> E
```

图里的实线表示可能的请求路径。一次普通的题目查询只会选中其中一个 Core。两个 Core 进程各有自己的 JVM、Spring 容器、内存和数据库连接池。它们可以从同一份 JAR 启动，只要在这台机器上使用不同的监听端口。

打开 `poj-core/src/main/resources/application.yml`，你已经有了以下配置。这里摘录相关行，供核对。

```yaml
spring:
  application:
    name: poj-core
server:
  port: 8080
eureka:
  instance:
    prefer-ip-address: true
    ip-address: 127.0.0.1
    instance-id: "${spring.application.name}:${server.port}"
```

启动第二个进程时传入 `--server.port=8090`，这个进程会用命令行里的端口计算实例 ID。两个实例的对应关系如下。

| 属性 | Core A | Core B |
| --- | --- | --- |
| 服务名 | poj-core | poj-core |
| 实例 ID | poj-core:8080 | poj-core:8090 |
| 实际地址 | 127.0.0.1:8080 | 127.0.0.1:8090 |
| 工作目录 | poj-core | poj-core |

相同的服务名把实例归到同一组，不同的实例 ID 让 Eureka 分别记录两个实例的状态。本机用端口区分就够了。将来若两台主机都用 8080，实例 ID 还需要包含主机标识或其他唯一值。

**本轮只增加 Core 的进程数。** Gateway 继续使用 `lb://poj-core`，Judge 的 `@LoadBalanced RestClient.Builder` 继续访问 `http://poj-core`。根 POM、Eureka、数据库结构沿用上一阶段。Judge 保持一个进程，当前 `DockerRunner.removeOrphans()` 会按同一个标签清理本机判题容器，启动另一份 Judge 可能清掉正在运行的容器。

## 二、给处理请求的实例做个标记

如果 A 和 B 返回相同的用户 JSON，光看页面很难分辨请求落到了哪里。我们在 Core 加一段实验代码，做两件事。

- 请求进入 Controller 前，用响应头 `X-POJ-Instance` 标出实例。PowerShell 可以直接读取这个头，原有返回 JSON 和前端类型都能继续使用。
- 请求完成后，记录处理实例、HTTP 方法、路径和响应码。这样即使 Judge 没有打印响应头，我们也能从两个 Core 的终端判断它调用了谁。

### 1. 新建一个 Java 文件

路径为 `poj-core/src/main/java/com/persimmon/pojbackend/config/LoadBalanceLabConfig.java`。注意模块目录是 `poj-core`，Java 根包仍然是 `com.persimmon.pojbackend`。

```java
package com.persimmon.pojbackend.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration(proxyBeanMethods = false)
@Profile("lb-lab")
public class LoadBalanceLabConfig implements WebMvcConfigurer {
    private static final Logger log = LoggerFactory.getLogger(LoadBalanceLabConfig.class);

    private final String instanceId;

    public LoadBalanceLabConfig(@Value("${eureka.instance.instance-id}") String instanceId) {
        this.instanceId = instanceId;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response,
                                     Object handler) {
                // 在 Controller 写入响应体前添加实验标记。
                response.setHeader("X-POJ-Instance", instanceId);
                return true;
            }

            @Override
            public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                        Object handler, Exception ex) {
                // 只记录路径和状态，避开请求头、JWT、源码及测试数据。
                log.info("[{}] {} {} -> {}", instanceId, request.getMethod(),
                        request.getRequestURI(), response.getStatus());
            }
        }).addPathPatterns("/health", "/api/auth/me", "/internal/judge/tasks/**");
    }
}
```

### 2. 理解这段代码是怎么工作的

`@Profile("lb-lab")` 让这个配置类只在实验启动参数生效时加载。平时用默认配置启动，就会关闭响应头和实验日志。这里的 Profile 名叫 `lb-lab`，判题由独立的 `poj-judge` 进程负责。

Spring MVC 找到处理路径的 Controller 后，会先执行拦截器的 `preHandle()`。返回 `true` 表示继续执行。等响应内容写出后，`afterCompletion()` 可以读到响应状态。我们用的 `instanceId` 与 Eureka 注册使用的是同一个配置值。两个进程分别解析一次，就能得到两个不同的标记。[Spring MVC 拦截器配置](https://docs.spring.io/spring-framework/reference/web/webmvc/mvc-config/interceptors.html)

这里仅观察三个路径。项目的 Spring Security 过滤器在 MVC 拦截器之前执行，所以认证失败的 401 可能没有实验响应头。后面的脚本会先登录，并把状态码与实例标记放在一起看。

## 三、先启动两个 Core，核对注册信息

### 1. 准备进程

启动 MySQL。若上一轮的 Core 或 Judge 还在运行，等已有提交完成后正常停止它们。已经启动的 Eureka 和 Gateway 可以复用。第一次先让 Judge 停着，减少空队列轮询日志。

在终端 1 启动 Eureka。

```powershell
mvn -pl poj-eureka spring-boot:run
```

在终端 2 打包一次 Core。这里跳过测试执行，使用已有的 Maven 版本号生成 JAR。

```powershell
mvn -pl poj-core package "-DskipTests"
```

看到 `BUILD SUCCESS` 后，在同一个终端进入模块目录并启动 A。

```powershell
Set-Location .\poj-core
java -jar .\target\poj-core-0.0.1-SNAPSHOT.jar --spring.profiles.active=lb-lab --server.port=8080
```

在终端 3 从 `POJbackend/` 进入同一模块目录，启动 B。

```powershell
Set-Location .\poj-core
java -jar .\target\poj-core-0.0.1-SNAPSHOT.jar --spring.profiles.active=lb-lab --server.port=8090
```

两个终端分别留着，记住哪个是 A，哪个是 B。两次 `java -jar` 都读取同一个构建产物，JVM 在启动时分别读取参数。工作目录选在 `poj-core/` 很重要，因为 Core 从 `./.env` 读取数据库密码和 JWT 密钥，从 `../judge-local.properties` 读取服务令牌。若修改了 Java 代码，需要先停掉两个进程，重新打包，再启动它们。

### 2. 直接访问两个实例，确认标记正确

另开一个 PowerShell 终端作为**观察窗口**。后面的注册表查询、登录和请求统计都在这个窗口执行。

```powershell
foreach ($port in 8080, 8090) {
    $reply = Invoke-WebRequest -UseBasicParsing -Uri "http://127.0.0.1:$port/health"
    [pscustomobject]@{
        Port = $port
        Status = [int]$reply.StatusCode
        Instance = $reply.Headers['X-POJ-Instance'] -join ','
    }
}
```

预期看到两行，分别为 `8080 / 200 / poj-core:8080` 和 `8090 / 200 / poj-core:8090`。这是对照实验，先确认两个实例确实可访问、标记能区分。这里直连 Core，`/health` 在目前的 `/api/**` 网关路由范围之外。

打开 [Eureka 管理页面](http://127.0.0.1:8761/)，应当在同一个 `POJ-CORE` 服务下看到两个 UP 实例。在观察窗口定义下面的函数，稍后可以重复调用。

```powershell
function Get-PojCoreInstances {
    $registry = Invoke-RestMethod -Uri 'http://127.0.0.1:8761/eureka/apps/POJ-CORE' -Headers @{ Accept = 'application/json' }
    $registry.application.instance | Select-Object instanceId, status, ipAddr,
        @{ Name = 'port'; Expression = { $_.port.'$' } }
}

Get-PojCoreInstances
```

等两个实例都出现后，在终端 4 启动 Gateway。若已经运行，等它刷新服务列表。

```powershell
mvn -pl poj-gateway spring-boot:run
```

## 四、实验一：一次登录，连续请求 Gateway

### 1. 登录一次，保留同一个 JWT

在观察窗口执行下面的代码。使用本地已有的测试账号，按提示输入用户名和密码，密码在输入时隐藏。请求经过 8088 的 Gateway。POJ 的登录响应字段叫 `accessToken`。

```powershell
$gatewayUrl = 'http://127.0.0.1:8088'
$credential = Get-Credential -Message '输入 POJ 测试账号和密码'
try {
    $loginBody = @{
        username = $credential.UserName
        password = $credential.GetNetworkCredential().Password
    } | ConvertTo-Json -Compress
    $loginResult = Invoke-RestMethod -Method Post -Uri "$gatewayUrl/api/auth/login" -ContentType 'application/json; charset=utf-8' -Body ([Text.Encoding]::UTF8.GetBytes($loginBody))
    if ([string]::IsNullOrWhiteSpace($loginResult.accessToken)) {
        throw '登录响应缺少 accessToken，请检查账号和登录接口'
    }
    $authHeaders = @{ Authorization = "Bearer $($loginResult.accessToken)" }
} finally {
    Remove-Variable credential, loginBody, loginResult -ErrorAction SilentlyContinue
}
```

### 2. 观察每次请求落到哪个实例

仍在观察窗口定义下面的函数。它顺序访问现有的 `GET /api/auth/me`，成功时读取实例标记和当前用户 ID，失败时保留状态码。这样下线实验中某次请求失败，后面的采样仍会继续。

```powershell
function Measure-PojCoreRequests {
    param(
        [int]$Count = 12,
        [int]$IntervalMs = 200
    )

    for ($i = 1; $i -le $Count; $i++) {
        $status = '连接失败或超时'
        $instance = '-'
        $userId = '-'
        try {
            $reply = Invoke-WebRequest -UseBasicParsing -Uri "$gatewayUrl/api/auth/me" -Headers $authHeaders -TimeoutSec 5 -ErrorAction Stop
            $status = [int]$reply.StatusCode
            $instance = $reply.Headers['X-POJ-Instance'] -join ','
            $userId = ($reply.Content | ConvertFrom-Json).id
        } catch {
            if ($null -ne $_.Exception.Response) {
                $status = [int]$_.Exception.Response.StatusCode
            }
        }

        [pscustomobject]@{
            Request = $i
            Time = Get-Date -Format 'HH:mm:ss'
            Status = $status
            Instance = $instance
            UserId = $userId
        }
        if ($i -lt $Count) {
            Start-Sleep -Milliseconds $IntervalMs
        }
    }
}

$samples = Measure-PojCoreRequests
$samples | Format-Table -AutoSize
$samples | Group-Object Status, Instance | Select-Object Count, Name
```

先关闭前端中会自动刷新数据的页面，尽量只让这 12 个请求通过 Gateway。以下是可能的输出节选，用户 ID 和先后顺序以你的实际结果为准。

```text
Request Time     Status Instance      UserId
------- ----     ------ --------      ------
      1 14:10:01    200 poj-core:8090 7
      2 14:10:01    200 poj-core:8080 7
      3 14:10:01    200 poj-core:8090 7
      4 14:10:02    200 poj-core:8080 7
```

看三个指标。两个实例都出现，说明 Gateway 确实在向两个进程分配请求。每次都返回 200，说明同一个 JWT 在两个实例上都通过了认证。用户 ID 相同，说明两个实例能识别同一位登录用户。Core 可以这样工作，是因为两个进程使用同一套 JWT 验签配置，且 `AuthController.me()` 使用令牌里的用户 ID 读取同一个数据库。

### 3. 为什么经常看到 A、B 交替？

Spring Cloud LoadBalancer 默认采用轮询算法 `RoundRobinLoadBalancer`。假设候选列表稳定为 `[A, B]`，忽略初始位置等实现细节，选取过程可以理解为下面的伪代码。

```text
position = position + 1
index = position % 实例数量
本次实例 = 实例列表[index]
```

列表中有两个元素，取余结果在 0 和 1 之间变化。实际实现使用原子计数器，初始位置可能不同。对同一个服务，其他请求也可能推进 Gateway 的计数器。列表刷新、成员变化也会影响观察顺序。稳定环境下连续 12 次通常能看到接近 6 比 6 的分布，验收时重点看两个实例是否都能正常返回。[Spring Cloud LoadBalancer 文档](https://docs.spring.io/spring-cloud-commons/reference/spring-cloud-commons/loadbalancer.html) · [5.1.0 轮询实现](https://github.com/spring-cloud/spring-cloud-commons/blob/v5.1.0/spring-cloud-loadbalancer/src/main/java/org/springframework/cloud/loadbalancer/core/RoundRobinLoadBalancer.java)

再想一个问题：如果 A 处理一次请求用 10 毫秒，B 用 500 毫秒，轮询会自动少分给 B 吗？默认轮询只按候选列表和计数位置选实例。请求数接近，并不能保证 CPU 使用率、响应时间或每个实例正在处理的请求数也相同。

## 五、实验二：观察 Judge 的领取和回报

打开 Docker Desktop，确认真实判题模式已开启，`POJ_JUDGE_FAKE` 未设置或值为 `false`。在终端 5 运行已经熟悉的命令。

```powershell
mvn -pl poj-judge spring-boot:run
```

先让队列保持空闲，观察两个 Core 终端。等待 Judge 拿到完整的实例列表后，应能在两边看到类似的日志。

```text
[poj-core:8080] POST /internal/judge/tasks/claim -> 204
[poj-core:8090] POST /internal/judge/tasks/claim -> 204
```

领取返回 204 表示这次没有任务可发。即便队列为空，每次轮询也实际发出了一个请求，Judge 也需要为它选择目标。Gateway 与 Judge 各有一套客户端缓存与轮询计数器，所以两边选择实例的顺序可以不同。

等已有任务全部完成后，从 `POJfrontend/` 运行 `npm run dev`，登录并提交一份已知正确的 Java 解答。此时只提交一份，便于按时间和提交 ID 对照日志。下面以提交 42 为例。

```text
Core A   [poj-core:8080] POST /internal/judge/tasks/claim -> 200
Judge    Claimed submission 42
Core B   [poj-core:8090] PUT /internal/judge/tasks/42/result -> 204
Judge    Reported submission 42 as AC
```

先后两次请求可以落在不同实例上。要是这次都到了同一实例，也可以在列表稳定后再提交一份错误解答，观察 WA 和对应的回报路径。注意分辨领取时的 204 和回报时的 204，后者表示 Core 已确认该次回报。

**为什么 B 能接受 A 发出去的任务结果？** 追踪现有代码就能回答。

1. A 在 `InternalJudgeTaskService.claim()` 的事务里调用 `nextPendingIdForUpdate()` 和 `claimForWorker()`，锁定候选记录，把状态、开始时间和领取凭证写进 MySQL。事务提交后，其他连接能读到这些数据。
2. Judge 在 Docker 里评测，回报时携带服务令牌、提交 ID、领取凭证和判题结果。B 使用共享服务令牌验证调用者，再通过 `finishWorkerClaim()` 对同一个数据库做条件更新。
3. 如果第一次已经写入 AC，但确认响应丢了，后续回报即使交给另一个 Core，也能根据同一凭证和终态识别重复成功。若凭证或判题结果冲突，Core 会拒绝覆盖已有结果。

这一组实验主要观察请求落点和共享状态。当前只有一个 Judge 串行执行 Docker 任务，所以启动两个 Core 并不会把一份提交拆给两个 Worker 并行判题。

## 六、实验三：一个实例下线后，谁来发现变化？

先等所有提交进入终态，再停止 Judge，关闭前端自动请求。接下来只发送只读的 `/api/auth/me`，方便对照。保留 Eureka、Gateway、A 和 B，继续用原来的观察窗口和 JWT。

### 1. 正常关闭 B

先在观察窗口开始采样。命令运行时，切到终端 3，给 8090 的 Core 按一次 Ctrl+C，等它完成关闭。观察窗口会逐行显示结果，并把采样结果存入变量。

```powershell
Measure-PojCoreRequests -Count 60 -IntervalMs 1000 | Tee-Object -Variable normalExit | Format-Table
$normalExit | Group-Object Status, Instance | Select-Object Count, Name
Get-PojCoreInstances
```

这里的 60 次是观察样本数，每次请求本身也要花时间。如果最后列表仍未更新，可以再次执行 `Get-PojCoreInstances`，再运行 `Measure-PojCoreRequests -Count 8`。

正常关闭时，Core 有机会在退出前向 Eureka 发送注销请求。注册中心更新之后，Gateway 还要刷新它自己的实例列表。过渡期间可能有请求选中刚退出的 B，出现连接错误，也可能恰好全部成功。等列表稳定为只有 A 后，后续成功请求应都由 8080 处理。

### 2. 让 B 重新加入

在刚才的终端 3 中，工作目录仍为 `poj-core/`，再次运行：

```powershell
java -jar .\target\poj-core-0.0.1-SNAPSHOT.jar --spring.profiles.active=lb-lab --server.port=8090
```

在观察窗口执行 `Get-PojCoreInstances`。等注册表恢复两个实例，再执行 `Measure-PojCoreRequests`。看到两种标记重新出现，说明 Gateway 能在运行期间接纳新增实例。继续做下一步之前，先确认这一步成功。

### 3. 对比突然退出

这一步只针对刚才手动启动的本地实验实例 B。打开 Windows 任务管理器的「详细信息」，用终端 3 最新启动日志中的 **PID** 定位 B 对应的 Java 进程。可以先在观察窗口用下面的只读命令核对监听 8090 的 PID。

```powershell
Get-NetTCPConnection -LocalPort 8090 -State Listen |
    Select-Object LocalAddress, LocalPort, OwningProcess
```

确认 `OwningProcess` 与 B 的启动 PID 一致。重新开始采样，随后在任务管理器里只对这个 PID 执行「结束任务」，模拟进程来不及主动注销的情况。若 PID 对不上，跳过强制退出，先核实端口归属。

```powershell
Measure-PojCoreRequests -Count 45 -IntervalMs 1000 | Tee-Object -Variable abruptExit | Format-Table
$abruptExit | Group-Object Status, Instance | Select-Object Count, Name
Get-PojCoreInstances
```

这时可以同时看三个地方。

| 观察位置 | 可能看到的现象 | 对应原因 |
| --- | --- | --- |
| 直接访问 8090 的 `/health` | 连接失败 | B 进程已经退出 |
| Eureka 页面或注册表接口 | 仍能看到 B 为 UP | 注册中心尚未确认租约失效，或正在保护现有注册记录 |
| 通过 8088 访问 `/api/auth/me` | 有的请求由 A 成功处理，有的失败 | Gateway 的候选列表里可能仍然有 B |

Eureka 使用心跳续约。突然退出时，注册中心需要等租约过期并执行剔除，客户端还要刷新缓存。小规模本地环境中，掉一个实例就可能使续约比例明显降低，触发 Eureka 的自我保护，失效记录有可能长时间保留。**不要把某个固定秒数当成恢复承诺。** 看到管理页面的保护提示时记录现象即可，随后用原来的 8090 命令重新启动 B，待它恢复注册，再按 Ctrl+C 正常关闭它。[Eureka 的心跳与注册机制](https://docs.spring.io/spring-cloud-netflix/reference/spring-cloud-netflix.html)

还要区分两种失败。候选列表为空时，Gateway 的负载均衡过滤器默认返回 503。列表里有 B 但连不上时，已经选出了实例，后续连接失败可能呈现其他 5xx 或超时。这里没有配置 Gateway 的失败重试，选中故障实例的那次请求可能直接失败。[Gateway 负载均衡过滤器](https://docs.spring.io/spring-cloud-gateway/reference/spring-cloud-gateway-server-webflux/global-filters.html)

## 七、收尾与排查

在观察窗口清理本次登录使用的请求头变量，或直接关闭该终端。

```powershell
Remove-Variable authHeaders -ErrorAction SilentlyContinue
```

正常停止开启 `lb-lab` 的 A 和 B，回到 `POJbackend/`，用日常命令启动一个默认配置的 Core。等它注册成功后再启动 Judge。Eureka 和 Gateway 若一直在运行，可以继续使用。

```powershell
# 分别在两个终端执行
mvn -pl poj-core spring-boot:run
mvn -pl poj-judge spring-boot:run
```

| 如果遇到问题 | 优先核对 |
| --- | --- |
| 两个直连健康检查都是 200，但标记为空 | 两个进程启动日志中是否激活了 `lb-lab`，JAR 是否在新增配置类后重新打包 |
| Eureka 只出现一个 Core | 看两个终端的实际端口，再核对实例 ID 是否分别包含 8080 和 8090 |
| 注册表显示两份，Gateway 暂时只打到一份 | 等客户端缓存刷新，再重复采样。确认 Gateway 的 URI 是 `lb://poj-core` |
| 两个实例交替出现 200 和 401 | 核对各自工作目录和 JWT 配置来源，尤其是覆盖文件配置的环境变量。若全部 401，先重新登录 |
| Judge 能启动但一直看不到领取日志 | 空队列时看 Core 的 204 日志，检查 Docker 初始化是否成功，以及 Judge 当前拉取到的服务名 |
| Gateway 或 Judge 发现 B 故障后仍偶尔失败 | 对照 B 的实际监听状态、Eureka 列表和客户端刷新时刻，分别判断问题出在哪一层 |

实验记录只需保留三项：同一个 JWT 是否能在 A、B 上都返回同一用户，某次提交的领取和回报分别由谁处理，正常关闭与突然退出后注册表变化有什么不同。用这三项就能判断自己是否理解了客户端负载均衡、共享状态和服务发现延迟。
