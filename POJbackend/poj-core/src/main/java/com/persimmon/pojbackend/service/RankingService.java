package com.persimmon.pojbackend.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.persimmon.pojbackend.entity.User;
import com.persimmon.pojbackend.mapper.RankingMapper;
import com.persimmon.pojbackend.mapper.UserMapper;
import com.persimmon.pojbackend.vo.RankingVO;
import com.persimmon.pojbackend.vo.RankingVO.Entry;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class RankingService {
    private static final Logger log = LoggerFactory.getLogger(RankingService.class);
    private static final String KEY = "poj:rank:solved:v1";
    private static final String LOCK = "poj:lock:rank:solved:v1";

    // 在同一个脚本中读自己的名次和榜首，避免两次读之间快照过期。
    // 空列表代表没有快照。已有快照至少返回两个字符串。
    private static final DefaultRedisScript<List> READ = new DefaultRedisScript<>("""
            if redis.call('EXISTS', KEYS[1]) == 0 then return {} end
            local pos = redis.call('ZREVRANK', KEYS[1], ARGV[1])
            local score = redis.call('ZSCORE', KEYS[1], ARGV[1])
            local result = {tostring(pos and pos + 1 or 0), score or '0'}
            local rows = redis.call('ZRANGE', KEYS[1], 0, tonumber(ARGV[2]) - 1, 'REV', 'WITHSCORES')
            for i = 1, #rows, 2 do
                if rows[i] ~= '!empty' then
                    table.insert(result, rows[i])
                    table.insert(result, rows[i + 1])
                end
            end
            return result
            """, List.class);

    // 小题库一次构建。只在最后用 RENAME 替换正式 Key。
    private static final DefaultRedisScript<Long> PUBLISH = new DefaultRedisScript<>("""
            redis.call('ZADD', KEYS[2], 0, '!empty')
            redis.call('EXPIRE', KEYS[2], 30)
            for i = 1, #ARGV, 2 do
                redis.call('ZADD', KEYS[2], ARGV[i], ARGV[i+1])
            end
            redis.call('RENAME', KEYS[2], KEYS[1])
            return 1
            """, Long.class);

    private final RankingMapper rankings;
    private final UserMapper users;
    private final StringRedisTemplate redis;
    private final RedissonClient redisson;

    public RankingService(RankingMapper rankings, UserMapper users,
                          StringRedisTemplate redis, RedissonClient redisson) {
        this.rankings = rankings;
        this.users = users;
        this.redis = redis;
        this.redisson = redisson;
    }

    private static String member(long id) {
        return String.format(Locale.ROOT, "%019d", id);
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "排行榜暂不可用");
    }

    public RankingVO get(long uid, int limit) {
        List<?> data;
        try {
            data = read(uid, limit);
            if (data.isEmpty()) {
                data = rebuildOrRead(uid, limit);
            }
        } catch (RedisException | DataAccessException ex) {
            log.warn("Ranking snapshot failed error={}", ex.getClass().getSimpleName());
            throw unavailable();
        }
        if (data.isEmpty()) {
            throw unavailable();
        }
        return toView(uid, data);
    }

    private List<?> read(long uid, int limit) {
        List<?> data = redis.execute(READ, List.of(KEY), member(uid), Integer.toString(limit));
        if (data == null) {
            throw unavailable();
        }
        return data;
    }

    private List<?> rebuildOrRead(long uid, int limit) {
        RLock lock = redisson.getLock(LOCK);
        try {
            if (!lock.tryLock(800, TimeUnit.MILLISECONDS)) {
                return read(uid, limit); // 等待超时后再读一次，绝不绕过锁同时全表聚合。
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw unavailable();
        }
        try {
            List<?> current = read(uid, limit);
            if (!current.isEmpty()) {
                return current;
            }
            List<RankingMapper.Score> scores = rankings.scores();
            log.info("RANK_REBUILD users={}", scores.size());
            List<String> args = new ArrayList<>();
            for (RankingMapper.Score row : scores) {
                args.add(Long.toString(row.solved()));
                args.add(member(row.userId()));
            }
            String temp = KEY + ":tmp:" + UUID.randomUUID();
            redis.execute(PUBLISH, List.of(KEY, temp), args.toArray());
            return read(uid, limit);
        } finally {
            try {
                lock.unlock();
            } catch (IllegalMonitorStateException | RedisException ex) {
                log.warn("Ranking unlock failed error={}", ex.getClass().getSimpleName());
            }
        }
    }

    private RankingVO toView(long uid, List<?> data) {
        // 只查询当前页和自己的公开展示字段，避免逐个查用户。
        Set<Long> ids = new LinkedHashSet<>();
        ids.add(uid);
        for (int i = 2; i < data.size(); i += 2) {
            ids.add(Long.parseLong((String) data.get(i)));
        }
        Map<Long, String> names = new HashMap<>();
        for (User user : users.selectList(Wrappers.<User>lambdaQuery()
                .select(User::getId, User::getNickname)
                .in(User::getId, ids))) {
            String nickname = user.getNickname();
            names.put(user.getId(), nickname == null || nickname.isBlank()
                    ? "用户#" + user.getId() : nickname);
        }
        List<Entry> top = new ArrayList<>();
        for (int i = 2; i < data.size(); i += 2) {
            long id = Long.parseLong((String) data.get(i));
            top.add(new Entry(i / 2, Long.toString(id), names.getOrDefault(id, "未知用户"),
                    Long.parseLong((String) data.get(i + 1))));
        }
        long rank = Long.parseLong((String) data.get(0));
        Entry me = rank == 0 ? null : new Entry(rank, Long.toString(uid),
                names.getOrDefault(uid, "未知用户"), Long.parseLong((String) data.get(1)));
        return new RankingVO(top, me);
    }
}
