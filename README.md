## 这是一个用于学习的判题平台项目，名叫POJ(Persimmon Online Judge)

## 项目分为前端(POJfrontend)和后端(POJbackend)

## 项目技术选型架构
### 前端
Vue3, Pinia

### 后端
Springboot, Maven, Mybatis Plus

### 存储
Mysql

## 目前进度：
[*]表示正在进行 [-]表示已完成 []表示未进行

### 前端
[-] 初始化前端Vue项目
[-] 设计前端页面基础框架
[-] 登录界面和题库页面开发
[-] 题目详情、代码提交、判题结果页面开发
[-] 题目提交列表页面开发
[-] 管理员题目管理页面开发
[-] 题目草稿页面开发

### 后端

[-] 初始化后端Springboot框架
[-] 实现用户模块开发(JWT认证)
[-] 实现题目模块开发
[-] 实现分页查询和代码提交模块开发
[-] 实现判题沙箱模块开发
[*] 实现微服务

## 重要文件说明

### 环境变量
Core 的本地环境变量存放在 `POJbackend/poj-core/.env`。在 IDEA 中用 `POJ Core` 启动配置，或在 `POJbackend/` 运行 `mvn -pl poj-core spring-boot:run`。

### 后端 Maven 模块
`POJbackend/pom.xml` 聚合 `poj-core`、`poj-gateway` 和 `poj-judge`。在 IDEA 的 Maven 面板导入这个 POM，即可查看三个模块的生命周期。较早的教程用的是拆分前的目录，原 Core 源码现在位于 `POJbackend/poj-core/src/`。

### sql数据库建表相关语句
本地Mysql数据库建表语句在/POJbackend/sql/文件夹中

### 教程文件
本项目主要用于教学，因此构建过程将写成教学内容存放于前端和后端的/docs/tutor文件夹中。
