# 给 POJ 接入 Spring Cloud Gateway

这一章先给现有后端加一个独立的网关进程。网关监听 `127.0.0.1:8088`，把收到的 `/api/**` 请求按原路径转发到 `127.0.0.1:8080`。完成后，Vue 仍然请求 `/api/...`，开发代理会先把请求交给网关。

## 1. 先看请求会经过哪里

改造后，本地开发的请求链路是这样的：

```mermaid
flowchart LR
    A["浏览器"] -->|"请求 /api/problems?page=2"| B["Vite 开发服务器"]
    B -->|"转发到 127.0.0.1:8088"| C["Spring Cloud Gateway"]
    C -->|"转发到 127.0.0.1:8080"| D["现有 POJ 后端"]
    D --> E["MySQL"]
```

两个转发步骤各有一个目的。**Vite 的代理**服务于前端开发，浏览器请求当前页面所在站点的相对路径，Vite 收到 `/api` 请求后交给网关。**Spring Cloud Gateway** 是后端入口，负责判断请求应交给哪个业务服务。以后拆出多个服务时，可以在它这里增加路由。Vite 的代理配置只服务于开发环境。 [Vite 开发代理](https://vite.dev/config/server-options.html#server-proxy) · [Gateway 工作原理](https://docs.spring.io/spring-cloud-gateway/reference/spring-cloud-gateway-server-webflux/how-it-works.html)

举个例子。浏览器请求 `GET /api/problems?page=2&size=20`，Vite 把请求发到网关。网关用路径部分 `/api/problems` 匹配路由，然后把相同的请求方法、路径和查询参数送到 8080。当前配置也会传递 `Authorization: Bearer ...` 和请求体。Spring Security 在业务后端验 JWT，Controller 查询数据。后端发回的 HTTP 状态和响应体沿网关、Vite 返回，所以浏览器仍用你原来的方式处理 `200`、`401` 和 `403`。 [Gateway 请求匹配](https://docs.spring.io/spring-cloud-gateway/reference/spring-cloud-gateway-server-webflux/request-predicates-factories.html) · [现有权限配置](../../src/main/java/com/persimmon/pojbackend/config/SecurityConfig.java)

本地记住三个后端相关端口即可：

| 进程 | 端口 | 用途 |
| --- | --- | --- |
| 现有 POJ Web API | `8080` | 注册、登录、题目、提交和管理接口 |
| 判题 Worker | `8081` | 处理判题任务，这条 API 路由直接指向 8080 |
| 新的 Gateway | `8088` | 接收并转发前端 API 请求 |

## 2. 新建独立的 Gateway Maven 工程

在 `POJbackend` 下新建 `poj-gateway`。本章的网关是一个有自己 `pom.xml` 和启动类的独立 Maven 工程。现有 [POJ 后端 POM](../../pom.xml) 继续用于启动业务 API，可以在 IDEA 中把网关的 `pom.xml` 单独导入为 Maven 项目。

```text
POJbackend/
├── pom.xml
├── src/
└── poj-gateway/
    ├── pom.xml
    └── src/
        └── main/
            ├── java/com/persimmon/pojgateway/PojGatewayApplication.java
            └── resources/application.yml
```

### `POJbackend/poj-gateway/pom.xml`

当前 POJ 用 Spring Boot `4.2.0` 和 Java 21。这里使用与它匹配的 Spring Cloud 发布列车 `2026.0.0`，该列车包含 Gateway `5.1.0`。 `spring-cloud-dependencies` 是 BOM，用来管理 Spring Cloud 依赖版本。真正把 Gateway 引进工程的是下面的 starter，因此 starter 可以省略自己的版本号。 [Spring Cloud 2026.0.0 发布说明](https://spring.io/blog/2026/11/20/spring-cloud-2026-0-0-has-been-released/) · [Gateway WebFlux Starter](https://docs.spring.io/spring-cloud-gateway/reference/spring-cloud-gateway-server-webflux/starter.html)

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0
                             https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>4.2.0</version>
        <relativePath/>
    </parent>

    <groupId>com.persimmon</groupId>
    <artifactId>poj-gateway</artifactId>
    <version>0.0.1-SNAPSHOT</version>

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

    <dependencies>
        <dependency>
            <groupId>org.springframework.cloud</groupId>
            <artifactId>spring-cloud-starter-gateway-server-webflux</artifactId>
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

### `src/main/java/com/persimmon/pojgateway/PojGatewayApplication.java`

```java
package com.persimmon.pojgateway;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class PojGatewayApplication {
    public static void main(String[] args) {
        SpringApplication.run(PojGatewayApplication.class, args);
    }
}
```

这个类只负责启动。Spring Boot 根据 classpath 上的 Gateway starter 自动配置 WebFlux 和 Reactor Netty，路由配置会交给 Gateway 读取。业务工程继续运行已有的 Spring MVC Controller 和 MyBatis。把网关单独运行，两边就可以各用自己的 Web 运行时。 [Gateway WebFlux 运行时](https://docs.spring.io/spring-cloud-gateway/reference/spring-cloud-gateway-server-webflux/starter.html)

## 3. 写第一条固定地址路由

在网关工程的 `src/main/resources/application.yml` 写入以下内容。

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
              uri: http://127.0.0.1:8080
              predicates:
                - Path=/api/**
```

从上往下读这段配置：

- **`server.address` 和 `port`** 决定网关自己在哪个地址接收请求。示例把它限定在本机环回地址。
- **`id: poj-api`** 给路由起名，便于以后看配置或排查日志。真正的下游地址在 `uri`。
- **`uri`** 指向已独立运行的 POJ Web API。这里选固定地址，适合先看清这条转发链路。
- **`Path=/api/**`** 是匹配条件。 `/api/auth/login`、`/api/problems/7`、`/api/admin/problems/7/publish` 都会匹配。请求路径上的 `/api` 会继续传给后端，因为现有 Controller 正是用这个前缀。
- **`spring.cloud.gateway.server.webflux.routes`** 是当前 WebFlux 版 Gateway 的路由配置路径。照抄旧教程里的配置前缀时，容易出现进程已经启动但路由未生效的情况。 [Gateway 5.1 路由配置示例](https://docs.spring.io/spring-cloud-gateway/reference/spring-cloud-gateway-server-webflux/request-predicates-factories.html)

Gateway 内部先用路由条件决定要不要接管请求。匹配成功后，请求进入过滤器链，HTTP 路由过滤器用目标地址向下游发起请求。拿到下游响应后，响应写回过滤器把状态码和响应数据返回客户端。以后如果需要改路径，可以增加对应的路由过滤器。本章把路径完整交给业务服务，`/health` 等路径也因为不匹配这条路由而不会转发。 [Gateway 过滤与转发流程](https://docs.spring.io/spring-cloud-gateway/reference/spring-cloud-gateway-server-webflux/global-filters.html)

## 4. 先绕开浏览器，验证网关这一段

打开两个 PowerShell 窗口。第一个启动当前的业务 API：

```powershell
Set-Location E:\Projects\POJ\POJbackend
mvn spring-boot:run
```

第二个启动独立的网关：

```powershell
Set-Location E:\Projects\POJ\POJbackend\poj-gateway
mvn spring-boot:run
```

网关首次启动要下载 Spring Cloud 依赖。等两边启动后，在另一个终端执行：

```powershell
curl.exe -i 'http://127.0.0.1:8080/health'
curl.exe -i 'http://127.0.0.1:8088/api/problems?page=2&size=20'
curl.exe -i 'http://127.0.0.1:8088/health'
```

| 请求 | 预期 | 能确认什么 |
| --- | --- | --- |
| 直连 `8080/health` | `200` | 业务后端可访问。 |
| 通过 `8088/api/problems`，未携带 JWT | `401` | 网关匹配了 API 路由，请求到达后端的鉴权逻辑。 |
| 访问 `8088/health` | `404` | 网关只配置了 `/api/**`，这条路径没有匹配的路由。 |

这组检查能把「后端没启动」「网关没匹配到路由」「业务鉴权拒绝」这三类问题区分开。此时可以先不开判题 Worker。

## 5. 让 Vue 的开发代理指向网关

打开 [POJfrontend/vite.config.ts](../../../POJfrontend/vite.config.ts)，把当前 `/api` 的代理目标端口从 `8080` 改成 `8088`。完整配置如下：

```ts
import vue from '@vitejs/plugin-vue'
import { defineConfig } from 'vite'

export default defineConfig({
  plugins: [vue()],
  server: {
    proxy: {
      '/api': 'http://127.0.0.1:8088',
    },
  },
})
```

重新启动 Vite：

```powershell
Set-Location E:\Projects\POJ\POJfrontend
npm run dev
```

按开发服务器输出的地址打开页面，用已有账号登录、查看题目，再翻一次页。这样同时覆盖了 POST 的 JSON 请求体、受保护 GET 的 Bearer Token，以及分页的查询参数。也可以用管理员账号打开题目管理，确认 `/api/admin/**` 同样经网关到达业务后端。

浏览器 Network 面板里看到的仍是 Vite 的地址，例如 `http://localhost:5173/api/auth/login`。这是浏览器实际访问的入口，Vite 到 8088、Gateway 到 8080 是两个服务器之间的请求。想亲自确认中间确实经过网关，可以在退出登录后暂时停止 Gateway，再点一次登录。保持业务后端运行时，直连 `8080/health` 仍成功，浏览器的 API 请求则会失败。重新启动网关后，登录恢复。

## 6. 遇到问题先查哪一层

| 现象 | 先检查 |
| --- | --- |
| 启动时说端口已被占用 | 检查 8088 是否已有另一个进程；如果改网关端口，Vite 的代理目标也要同步改。 |
| 8080 健康检查通过，但直连 8088 的 API 得到 `404` | 核对你启动的是网关工程，确认 YAML 缩进与 `server.webflux.routes` 前缀。 |
| 8088 有响应，但访问 API 报连接上游失败或 `5xx` | 检查网关的 `uri` 和业务进程的实际端口。 |
| 直接请求 8088 正常，浏览器却报代理错误 | 核对 Vite 的目标端口并重启 Vite。 |
| 普通账号访问管理员接口得到 `403` | 到达业务后端后，原有管理员权限校验在生效。 |

这章验收通过后，POJ 就有了一个真正可运行的统一 API 入口。接下来拆 Judge 时，前端仍可以沿用现在的入口，重点转到业务服务和判题服务之间怎样传递任务与结果。
