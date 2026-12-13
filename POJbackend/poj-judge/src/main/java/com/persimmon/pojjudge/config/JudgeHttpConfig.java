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
