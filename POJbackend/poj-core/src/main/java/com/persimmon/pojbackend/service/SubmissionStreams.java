package com.persimmon.pojbackend.service;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Service
public class SubmissionStreams {
    private static final Logger log = LoggerFactory.getLogger(SubmissionStreams.class);
    private final SubmissionService submissions;
    private final JwtSessionService sessions;
    // 一个浏览器标签页一条连接。同一份提交可以同时有多条连接。
    private final Set<Stream> streams = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService timer =
            Executors.newSingleThreadScheduledExecutor();

    public SubmissionStreams(SubmissionService submissions, JwtSessionService sessions) {
        this.submissions = submissions;
        this.sessions = sessions;
    }

    @PostConstruct
    void start() {
        // 独立调度，避免占用原有 Outbox 的定时任务线程。
        timer.scheduleWithFixedDelay(() -> {
            for (Stream stream : streams) {
                stream.update(true);
            }
        }, 10, 10, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() {
        timer.shutdownNow();
        streams.forEach(Stream::close);
    }

    public SseEmitter open(long uid, long id, Jwt jwt) {
        // 在提交 HTTP 响应前校验归属，别人和不存在的记录都返回 404。
        submissions.statusOfMine(uid, id);
        Stream stream = new Stream(uid, id, jwt);
        stream.emitter.onCompletion(stream::forget);
        stream.emitter.onTimeout(stream::close);
        stream.emitter.onError(error -> stream.forget());
        streams.add(stream);
        log.info("SSE_OPEN id={}", id);
        // 登记完成以后再读，补上第一次查询到登记之间的变化。
        stream.update(false);
        return stream.emitter;
    }

    public void changed(long id) {
        for (Stream stream : streams) {
            if (stream.id == id) {
                stream.update(false);
            }
        }
    }

    private final class Stream {
        private final long uid;
        private final long id;
        private final Jwt jwt;
        private final SseEmitter emitter = new SseEmitter(130_000L);
        private String last;
        private int ticks;

        Stream(long uid, long id, Jwt jwt) {
            this.uid = uid;
            this.id = id;
            this.jwt = jwt;
        }

        // 只串行化这一条连接，避免心跳和订阅回调交叉写入、旧查询晚到。
        synchronized void update(boolean tick) {
            if (!streams.contains(this)) return;
            try {
                // HTTP 握手后的写操作不会重新执行 Spring Security 过滤器。
                if (!sessions.active(jwt)) {
                    close();
                    return;
                }
                if (tick) {
                    ticks++;
                    emitter.send(SseEmitter.event().comment("ping"));
                    // 每三轮补查一次题目状态，防止 Redis 通知丢失后页面卡住。
                    if (ticks % 3 != 0) return;
                }
                String status = submissions.statusOfMine(uid, id);
                if (!status.equals(last)) {
                    emitter.send(SseEmitter.event().name("status").data(status));
                    last = status;
                    log.info("SSE_SEND id={} status={} source={}", id, status,
                            tick ? "repair" : "snapshot-or-event");
                }
                if (!"PENDING".equals(status) && !"RUNNING".equals(status)) {
                    close();
                }
            } catch (IOException ex) {
                // 网络写失败交给 Servlet 容器完成异步错误处理。
                forget();
            } catch (RuntimeException ex) {
                log.warn("SSE_CHECK_FAILED id={} error={}", id, ex.getClass().getSimpleName());
                close();
            }
        }

        void forget() {
            if (streams.remove(this)) {
                log.info("SSE_CLOSE id={}", id);
            }
        }

        synchronized void close() {
            if (!streams.remove(this)) return;
            log.info("SSE_CLOSE id={}", id);
            emitter.complete();
        }
    }
}
