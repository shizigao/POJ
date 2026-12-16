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
import org.springframework.cloud.client.loadbalancer.LoadBalanced;


@Component
public class InternalJudgeClient {
    private static final String TASKS = "/internal/judge/tasks";

    private final RestClient http;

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

    public JudgeTask claim(Long submissionId) {
        String path = TASKS + "/claim";
        if (submissionId != null) {
            // 参数来自已经解析过的正整数，不拼接原始消息文本。
            path += "?submissionId=" + submissionId;
        }
        ResponseEntity<JudgeTask> response = http.post()
                .uri(path)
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