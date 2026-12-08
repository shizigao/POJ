package com.persimmon.pojbackend.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 仅在 judge Profile 生效时开启 Spring 的定时任务调度。
 * 例如用 judge Profile 启动判题进程后，Spring 会定时调用 JudgeWorker.poll()。
 */
@Configuration
@Profile("judge")
@EnableScheduling
public class JudgeConfig {
}
