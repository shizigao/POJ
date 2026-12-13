# Eureka 第一阶段：让 Gateway 按服务名找到 Core

这次做一个可以亲眼验证的实验。先通过网关打开题目列表，再把 Core 从 8080 换到 8090。**让 Gateway 一直运行，刷新题目列表仍然能拿到数据**，就说明网关已经能跟随 Core 的地址变化。

本文所有相对路径和 Maven 命令都以 `POJbackend/` 为起点。沿用项目的 Java 21、Spring Boot 4.2.0、Spring Cloud 2026.0.0，后者管理 Spring Cloud Netflix 和 Gateway 5.1.0 的版本。[官方版本说明](https://spring.io/blog/2026/11/20/spring-cloud-2026-0-0-has-been-released/)

## 一、先把两条通信路径画出来

```mermaid
sequenceDiagram
    participant C as Core
    participant E as Eureka 8761
    participant G as Gateway 8088
    participant B as 浏览器经 Vite
    C->>E: 注册 poj-core、主机和端口
    loop 周期性续约
        C->>E: 心跳
    end
    loop 周期性刷新
        G->>E: 获取注册信息
        E-->>G: 返回服务实例信息
    end
    B->>G: GET /api/problems
    G->>G: 匹配路由，从已发现的实例中选一个
    G->>C: GET /api/problems
    C-->>G: 返回题目分页数据
    G-->>B: 返回响应
```

读图时，先看注册和刷新。Core 知道自己监听的端口，启动后把地址登记到 Eureka。Gateway 的 Eureka 客户端拉取注册信息，在进程内保存一份。二者都需要事先知道注册中心的地址，本机用 `http://127.0.0.1:8761/eureka/`。服务发现把各个业务服务的地址变化集中到注册表里，调用方仍然需要一个能找到注册中心的入口。

再看用户请求。Gateway 用 `Path=/api/**` 判断该匹配哪条路由，路由里的 `lb://poj-core` 指定目标服务。Spring Cloud LoadBalancer 从服务发现提供的候选实例中选一个，网关再向选中的主机和端口发 HTTP 请求。业务数据直接在 Gateway 和 Core 之间传输。即使目前只有一个 Core，也可以通过换端口观察实例列表如何更新。[Gateway 的负载均衡过滤器](https://docs.spring.io/spring-cloud-gateway/reference/spring-cloud-gateway-server-webflux/global-filters.html)

| 进程 | 注册自己 | 拉取列表 | 本轮职责 |
| --- | --- | --- | --- |
| poj-eureka | 关闭 | 关闭 | 单节点注册中心，接收注册和查询 |
| poj-core | 开启 | 关闭 | 提供 API，把自己的地址告诉 Eureka |
| poj-gateway | 关闭 | 开启 | 查找 Core，转发浏览器的 API 请求 |
| poj-judge | 本轮未接入 | 本轮未接入 | 继续按配置的固定地址领取任务和回报结果 |

**换端口实验期间先停掉 Judge。** 它当前默认访问 8080，等实验结束恢复 Core 的端口后再启动。单纯验证题目列表只用到 MySQL、Eureka、Core 和 Gateway。

## 二、新建注册中心模块

### 1. 建目录，加入 Maven 聚合

按现有的平级模块布局建下面三个文件。手动建目录即可，IDEA 里可以先用普通目录创建，写完 POM 后统一导入。

```text
POJbackend/
├── pom.xml
├── poj-eureka/
│   ├── pom.xml
│   └── src/main/
│       ├── java/com/persimmon/pojeureka/PojEurekaApplication.java
│       └── resources/application.yml
├── poj-core/
├── poj-gateway/
└── poj-judge/
```

根目录 `pom.xml` 里只替换原来的 `<modules>` 块。

```xml
<modules>
    <module>poj-eureka</module>
    <module>poj-core</module>
    <module>poj-gateway</module>
    <module>poj-judge</module>
</modules>
```

这里声明的是 Maven 构建时要找的目录。服务怎样启动、运行后向谁注册，由后面的 Spring 配置决定。

### 2. 写入完整的 `poj-eureka/pom.xml`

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
    <artifactId>poj-eureka</artifactId>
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
            <artifactId>spring-cloud-starter-netflix-eureka-server</artifactId>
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

回忆上次学的聚合和继承。三个现有子模块都直接继承 Spring Boot 的父 POM。Gateway 导入的 Spring Cloud BOM 只对它自己的依赖管理生效，所以新模块也要导入一次。BOM 负责指定兼容版本，下面普通的 `<dependencies>` 才真正引入 Eureka Server。

### 3. 写启动类 `PojEurekaApplication.java`

```java
package com.persimmon.pojeureka;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.netflix.eureka.server.EnableEurekaServer;

@SpringBootApplication
@EnableEurekaServer
public class PojEurekaApplication {
    public static void main(String[] args) {
        SpringApplication.run(PojEurekaApplication.class, args);
    }
}
```

`@EnableEurekaServer` 启用服务端功能。启动后它会提供管理页面和注册协议需要的 HTTP 接口。注册信息保存在内存里，POJ 的 MySQL 继续存业务数据。

### 4. 写 `poj-eureka/src/main/resources/application.yml`

```yaml
server:
  address: 127.0.0.1
  port: 8761

spring:
  application:
    name: poj-eureka

eureka:
  instance:
    hostname: 127.0.0.1
  client:
    # 本地只启动一个注册中心，关闭它自身的客户端注册和拉取。
    register-with-eureka: false
    fetch-registry: false
    service-url:
      defaultZone: http://127.0.0.1:8761/eureka/
```

为什么注册中心自己还有 `client` 配置？Eureka Server 支持多个节点相互协作，默认也具备客户端能力。我们本机只有一个节点，关闭它作为客户端的两项操作后，它仍然能接收其他应用的注册请求。管理页面用根路径 `/`，客户端用 `/eureka/`。特别留意 `defaultZone` 的大小写，它是 Map 中的键，应按示例拼写。[Eureka 官方单节点配置与客户端说明](https://docs.spring.io/spring-cloud-netflix/reference/spring-cloud-netflix.html)

在 IDEA 的 Maven 面板刷新根 POM，确认出现第四个模块。现在可以在第一个终端启动注册中心。

```powershell
mvn -pl poj-eureka spring-boot:run
```

打开 [Eureka 管理页面](http://127.0.0.1:8761/)，找到 **Instances currently registered with Eureka**。此时还没启动 Core，列表为空符合预期。保持这个窗口运行。

## 三、让 Core 注册自己的地址

### 1. 调整 `poj-core/pom.xml`

找到现有的 `<properties>`。将它替换成以下内容，并紧接着放入 `<dependencyManagement>`。MyBatis-Plus 的版本继续保留。

```xml
<properties>
    <java.version>21</java.version>
    <mybatis-plus.version>3.5.18.1</mybatis-plus.version>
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

在与 Security、MyBatis-Plus 同级的普通 `<dependencies>` 里面追加客户端依赖。

```xml
<dependency>
    <groupId>org.springframework.cloud</groupId>
    <artifactId>spring-cloud-starter-netflix-eureka-client</artifactId>
</dependency>
```

Spring Cloud 的自动配置会根据依赖和配置创建 Eureka Client。Core 和 Gateway 沿用各自的启动类即可，只有上面的注册中心启动类使用 `@EnableEurekaServer`。

### 2. 修改 `poj-core/src/main/resources/application.yml`

你现在的 Maven 模块叫 `poj-core`，而配置里的应用名仍然是 `POJbackend`。服务注册默认使用 `spring.application.name`。先在原来的 `spring.application` 下面把 `name: POJbackend` 改成 `name: poj-core`，再在文件末尾追加下面的顶层配置。这里的 `eureka:` 与 `spring:`、`server:` 同级。

```yaml
eureka:
  instance:
    # 三个进程都在同一台 Windows 主机上，显式公布回环地址。
    prefer-ip-address: true
    ip-address: 127.0.0.1
    instance-id: "${spring.application.name}:${server.port}"
  client:
    register-with-eureka: true
    fetch-registry: false
    service-url:
      defaultZone: http://127.0.0.1:8761/eureka/
```

这里选择本机回环地址，是为了避免 Docker Desktop、虚拟网卡等影响客户端选择 IP。将来跨机器或在不同容器里部署，需要公布调用方可访问的地址。

这三个值各管一件事。

| 配置 | 8080 启动时的值 | 含义 |
| --- | --- | --- |
| `spring.application.name` | `poj-core` | Gateway 要查找的逻辑服务名 |
| `eureka.instance.instance-id` | `poj-core:8080` | 注册表中这一份运行实例的标识 |
| `server.port` | `8080` | Core 实际监听的端口 |

换端口时，逻辑服务名稳定，实例标识和访问端口会跟着变。这个实例 ID 适用于本机固定端口实验。

### 3. 看第一条注册记录

启动 MySQL，刷新 Maven。在第二个终端运行下面的命令，或者使用已有的 IDEA **POJ Core** 配置。二选一，避免两个进程同时占用 8080。

```powershell
mvn -pl poj-core spring-boot:run
```

先直接打开 [Core 健康检查](http://127.0.0.1:8080/health)，应看到 `{"status":"UP"}`。再刷新注册中心页面，等待出现 `POJ-CORE` 和 `UP`。页面上服务名显示成大写是正常的。Core 继续从模块目录的 `.env` 和上一级的 `judge-local.properties` 加载已有配置。

想看 Gateway 能获取到的地址，可以在另一个 PowerShell 终端查询 Eureka 的 HTTP 接口。刚注册时若查到 404，稍等再查一次。

```powershell
$registry = Invoke-RestMethod -Uri 'http://127.0.0.1:8761/eureka/apps/POJ-CORE' -Headers @{ Accept = 'application/json' }
$registry.application.instance | Select-Object instanceId, status, ipAddr,
    @{ Name = 'port'; Expression = { $_.port.'$' } }
```

Eureka 的 JSON 用一个对象描述端口，里面的 `$` 字段存放端口数值，所以这里用 `$_.port.'$'` 读取。期望看到 `127.0.0.1` 和 `8080`。注册表的 `UP` 表示该实例报告的状态。我们还要通过网关实际查询题目，才能验证路由、鉴权和数据库访问。

## 四、让 Gateway 拉取服务列表并转发

### 1. 修改 `poj-gateway/pom.xml`

你已经在 Gateway 导入了 Spring Cloud 2026.0.0 的 BOM。在现有的 `spring-cloud-starter-gateway-server-webflux` 依赖后面并列添加以下两项。

```xml
<!-- 获取 Eureka 的服务实例列表 -->
<dependency>
    <groupId>org.springframework.cloud</groupId>
    <artifactId>spring-cloud-starter-netflix-eureka-client</artifactId>
</dependency>

<!-- 为 lb:// 路由选择目标实例 -->
<dependency>
    <groupId>org.springframework.cloud</groupId>
    <artifactId>spring-cloud-starter-loadbalancer</artifactId>
</dependency>
```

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

eureka:
  client:
    register-with-eureka: false
    fetch-registry: true
    service-url:
      defaultZone: http://127.0.0.1:8761/eureka/
```

注意 `id: poj-api` 是网关内部区分路由的名字，`lb://poj-core` 中的 `poj-core` 才是查注册表用的名字。这里保留一条明确的路由，服务地址由发现机制提供。自动生成路由的 Discovery Locator 可以保持默认关闭。这样外部仍从 `/api/**` 进入，`/internal/judge/**` 仍由 Judge 直连 Core 使用。

举例来说，浏览器请求 `/api/problems?page=1&size=20` 时，网关选出实例后，实际目标是 `http://127.0.0.1:8080/api/problems?page=1&size=20`。整个过程保留原来的路径、查询参数和用户的 Authorization 请求头，JWT 校验仍由 Core 完成。

### 3. 启动 Gateway 并建立对照

刷新 Maven 后，在第三个终端运行以下命令。

```powershell
mvn -pl poj-gateway spring-boot:run
```

等待服务列表刷新，然后做两次观察。

1. 在终端执行下面的请求。项目要求登录才能查看题目，未带 JWT 时应返回 `401`。这是一个快速检查，说明请求已经走到了需要认证的接口。
2. 在 `POJfrontend/` 运行 `npm run dev`，打开前端，正常登录并查看题目列表。按 F12 在 Network 里确认题目列表请求返回 `200`，并记下列表中的一道题。Vite 已经把 `/api` 代理到 8088。

```powershell
curl.exe -i "http://127.0.0.1:8088/api/problems?page=1&size=20"
```

此时 Eureka 页面上通常只看到 Core。Gateway 已经在用 Eureka，但它关闭了自身的注册。

## 五、验证服务发现：只给 Core 换端口

先确认 8080 时题目列表正常，再做这个实验。只切换 Core 的端口，能排除「网关重新加载了配置」这种解释。

1. 保持 Eureka、Gateway 和前端运行。确认 Judge 已停。在 Core 终端按 Ctrl+C，等它完成正常关闭。如果从 IDEA 启动，停止对应的 Core 进程。
2. 在 `POJbackend/` 运行下面的命令。参数只对本次进程生效。
3. 打开 [8090 的健康检查](http://127.0.0.1:8090/health)，刷新 Eureka 页面，重新执行第三节的注册表查询。确认新实例为 `poj-core:8090`，旧的 8080 实例已退出列表。
4. 回到题目列表，刷新页面或翻页，确认 Network 里新发出的 API 请求返回 `200`。此时旧端口已关闭，网关仍在 8088，能够拿到题目说明它找到了新实例。

```powershell
mvn -pl poj-core spring-boot:run "-Dspring-boot.run.arguments=--server.port=8090"
```

**为什么有时页面上已经能看到 8090，第一次刷新题目却失败了？** Core 报到、Eureka 更新对外提供的注册信息、Gateway 刷新本地列表分别发生。客户端会周期性刷新，心跳也按自己的节奏续约。切换期间，候选列表可能短暂为空，也可能仍有旧地址。等一两个刷新周期再试。正常关闭时客户端有机会主动注销，强制结束进程则可能要等租约过期和注册中心剔除，时间还会受到自我保护机制影响。[Eureka 注册与发现机制](https://docs.spring.io/spring-cloud-netflix/reference/spring-cloud-netflix.html)

### 实验结束，恢复完整判题流程

停止 8090 的 Core。重新按默认端口启动 Core，等 8080 在注册表里恢复后，再打开 Docker Desktop 并启动 Judge。两条命令分别占用一个终端。

```powershell
# 终端一
mvn -pl poj-core spring-boot:run
```

```powershell
# 终端二
mvn -pl poj-judge spring-boot:run
```

你之前已配置 Judge 自动加载共享令牌。它还会直接请求 `http://127.0.0.1:8080/internal/judge/tasks/claim`。本轮服务发现覆盖了 Gateway 到 Core 这一段。下一阶段再给 Judge 的 RestClient 接入服务发现，届时可以用同样的换端口实验验证判题链路。

## 六、遇到问题时按请求经过的顺序排查

| 现象 | 先检查什么 |
| --- | --- |
| Maven 找不到 `poj-eureka` | 终端当前目录是否为 `POJbackend/`，根 POM 的模块路径和新模块的 POM 是否都已保存 |
| Core 能直接访问，注册中心一直为空 | 检查 Core 的 Client 依赖、`register-with-eureka` 和 `defaultZone`。在 Core 日志里找向 8761 注册失败的原因 |
| 注册表出现 `POJBACKEND` | 核对 Core 的 `spring.application.name` 是否已改为 `poj-core`，确认重启的是本次修改后的应用 |
| Gateway 返回 503 | 默认找不到实例时会返回 503。先查注册表里的服务名和状态，再查 Gateway 的 `fetch-registry`、LoadBalancer 依赖和路由 URI |
| 请求提示连接旧端口失败 | 用注册表接口查看公布的 IP 和端口，确认旧实例已注销，等 Gateway 刷新列表 |
| 在 8088 请求 `/health` 得到 404 | 网关只匹配 `/api/**`。健康检查直接请求 Core 的 8080 或 8090 |
| 题目列表正常，提交一直处于 PENDING | 确认 Core 已切回 8080，再查看 Judge 日志、共享令牌和 Docker 状态 |

做完这轮，试着自己回答一个问题：如果明天再开一个运行在 8090 的 Core，同时保留 8080，注册表里会有几个服务名、几个实例？哪一个组件负责选择本次请求的目标？回看第一节的图，就能把服务注册、服务发现和负载均衡这三个动作串起来。
