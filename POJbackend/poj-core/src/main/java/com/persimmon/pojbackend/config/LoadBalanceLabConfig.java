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
