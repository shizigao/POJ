# Redis 第四、五阶段：用户提交限流与通过题数排行榜

这一次让同一个用户连续提交四次相同的正确代码。假设开始时没有用过提交额度，四次都在 10 秒内到达，而且这道题以前从未通过。你应该看到 **3 份提交、1 次限流、排行榜只增加 1 道题**。如果换成两个 Core 轮流接收请求，结果应该一样。

本章用同一种 Redis 数据结构 ZSet 解决两个问题。建议先做到第四节，确认限流，再写第五至八节，最后做一次联合实验。沿用你已经安装的 Spring Data Redis、Redisson、MyBatis-Plus，不引入新依赖。代码都在 `POJbackend/poj-core/src/main/java/com/persimmon/pojbackend/` 下，命令从 `E:\Projects\POJ\POJbackend` 执行。前端页面可以下一轮再做。

## 一、先沿着你现在的代码走一遍

```text
用户 JWT → Gateway → Core 的 SubmissionController.create
                        │
                        ├─ 新增：检查这个用户的两个时间窗口
                        │    拒绝 → HTTP 429 + Retry-After，到此结束
                        ↓
                SubmissionService.create（原有事务）
                requirePublished → INSERT submission → INSERT judge_outbox
                        ↓
                 RabbitMQ → Judge → Core 的 report → MySQL 记录 AC、WA 等

登录用户 → GET /api/rankings?limit=10
                        ↓
                 Redis 读取前十和自己的名次
                        ├─ 快照不存在 → 加锁 → 再查 → MySQL 按用户去重统计 → 写回 ZSet
                        ↓
                 批量查询展示名 → 返回 top 和 me
```

**本章约定**

- 对同一个已登录用户，任意连续 10 秒最多放行 3 次，任意连续 60 秒最多放行 15 次。不同题目、不同设备、不同 Core 共享同一份额度。用户 ID 取自经过校验的 JWT 的 sub。
- 统计通过身份认证、路径和请求体校验后进入提交方法的尝试。被 429 拒绝的不计入。放行之后即使题目不存在、事务回滚、判题失败也不退额度。限制的是提交尝试，不能靠反复请求无效题号免费访问 MySQL。
- 排行榜统计所有账号的历史 AC，包括管理员测试账号。每个用户每道题只计一次，零通过不上榜。同分按用户 ID 从大到小排，给不同的顺序名次。这个规则容易复现，后面会讲如何改变它。
- 排行榜允许短暂延迟。第一次读取生成一份有效期 30 秒的统计结果，过期后由下一次请求重建。判题结果仍以 MySQL 为准。需要等待 **判成 AC** 后再考虑榜单刷新时间。
- 限流依赖 Redis。它故障时新提交返回 503，避免无限制创建判题任务。排行榜也会在快照不可用时返回 503。提交记录查询继续走原来的 MySQL，题目详情仍沿用第 15、16 篇的降级策略。

这些数字和同分规则是实验选择。第 13 篇一次性批量提交的脚本从此可能收到 429，后续做吞吐实验时请按额度分批。

## 二、先用 ZSet 做两次小实验

在 PowerShell 执行 `docker exec -it poj-redis redis-cli`。进入 redis-cli 之后逐行输入。

```redis
ZADD poj:lab:17:time 1000 reqA 1000 reqB 9000 reqC
EXPIRE poj:lab:17:time 120
ZRANGE poj:lab:17:time 0 -1 WITHSCORES
ZCOUNT poj:lab:17:time (1000 +inf
ZREMRANGEBYSCORE poj:lab:17:time -inf 1000
ZCARD poj:lab:17:time

ZADD poj:lab:17:rank 4 0009 4 0010 2 0003
EXPIRE poj:lab:17:rank 120
ZRANGE poj:lab:17:rank 0 1 REV WITHSCORES
ZREVRANK poj:lab:17:rank 0009
ZADD poj:lab:17:rank 5 0009
ZSCORE poj:lab:17:rank 0009
ZCARD poj:lab:17:rank
DEL poj:lab:17:time poj:lab:17:rank
QUIT
```

第一组中，reqA 和 reqB 的分数都为 1000，但它们是不同成员，所以都存在。`(1000` 是开区间，只统计严格大于 1000 的成员，结果为 1。删除时上界写 1000，等于这个数也会删掉，剩下 reqC。

第二组中，取下标 0 到 1 得到前两名，先 0010 后 0009。ZREVRANK 返回从零开始的下标，0009 此时得到 1，用户看到的是第 2 名。再次 ZADD 同一个成员会更新原分数，所以最后 ZCARD 还是 3。若 ZADD 返回 0，可能只是没有新增成员，并不代表更新失败。

| 用途 | 一个 Key 对应什么 | member | score | 为什么 |
| --- | --- | --- | --- | --- |
| 限流 | 一个用户 | 每次请求的新 UUID | Redis 当前毫秒时间 | 同一毫秒的两次提交不能相互覆盖 |
| 排行榜 | 全部通过过题的用户 | 固定宽度用户 ID | 通过的不同题数 | 每个用户只占一个位置 |

Redis 的 ZSet 对成员去重，按 score 排序，同分再按成员字节顺序排序。REV 同时反转两个顺序。字符串 "9" 大于 "10"，所以把正数 BIGINT 补成 19 位，"000…010" 就能排在 "000…009" 前。ID 保存在成员字符串中，不必把大整数挤进浮点分数。参考 [ZRANGE 的顺序规则](https://redis.io/docs/latest/commands/zrange/) 和 [ZADD 更新规则](https://redis.io/docs/latest/commands/zadd/)。

## 三、第四阶段，为什么用滑动窗口加 Lua

### 3.1 先算一次边界

假设固定窗口每 10 秒清零。用户在第 9.9 秒发三次，第 10.1 秒又发三次，两个窗口都合规，实际却在 0.2 秒里放行了六次。滑动窗口每次都从请求到达的时刻往回看，使用左开右闭区间 `(now - 窗口长度, now]`。恰好满 10 秒的旧请求不再占用短窗口。

| 算法 | 保存的内容 | 适合什么需求 |
| --- | --- | --- |
| 固定窗口 | 桶编号和次数 | 开销小，能接受窗口交界处突发 |
| 滑动窗口日志 | 最近一段时间放行的时间点 | 严格限制任意连续时间段，本章每人至多 15 条 |
| 令牌桶 | 剩余令牌和上次补充时间 | 控制长期平均速率，并允许攒额度后突发 |

假设在第 0、2、4 秒各成功一次，第 7 秒第 4 次到达。过去 10 秒有 3 次，第 0 秒那一条要到第 10 秒才退出，所以还要等 3 秒。再假设长窗口也满了，最早释放一个长窗口名额需要 8 秒，那就得等 max(3, 8) = 8 秒。这个值是基于当前数据的建议，别的设备可能先用掉释放的名额。

### 3.2 为什么同一用户只用一个 Key？

一个 Key 保留最近 60 秒的成功放行记录。先清掉 60 秒以前的记录，再查 10 秒和 60 秒两个范围。短窗口退出的请求可能还占着长窗口，不能提前删除。若两个窗口分别扣次数，短窗口成功而长窗口拒绝，就可能误扣额度。

如果先在 Java 里 ZCOUNT，看到 2，再决定 ZADD，两个 Core 可能一起看到 2，最终都放行。用 Lua 把清理、判断、写入放在 Redis 服务端一次执行，其他客户端不能插入。这里只涉及 Redis 内部数据，不需要申请一把锁再通过网络反复读写。上一章缓存重建还包含 Java 调用 MySQL，才需要跨命令持有锁。

### 3.3 新建 service/SubmissionRateLimiter.java

```java
package com.persimmon.pojbackend.service;

import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class SubmissionRateLimiter {
    private static final Logger log = LoggerFactory.getLogger(SubmissionRateLimiter.class);

    // 返回 0 表示放行，正数表示至少还要等待多少毫秒。
    private static final DefaultRedisScript<Long> CHECK = new DefaultRedisScript<>("""
            local key = KEYS[1]
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            redis.call('ZREMRANGEBYSCORE', key, '-inf', now - 60000)

            local function waitFor(window, limit)
                local count = redis.call('ZCOUNT', key, '(' .. (now - window), '+inf')
                if count < limit then
                    return 0
                end
                -- 从最新一条向前数，找到第 limit 条记录的时间。
                local entry = redis.call('ZRANGE', key, limit - 1, limit - 1, 'REV', 'WITHSCORES')
                return tonumber(entry[2]) + window - now
            end

            local wait = math.max(waitFor(10000, 3), waitFor(60000, 15))
            if wait > 0 then
                return wait
            end
            redis.call('ZADD', key, now, ARGV[1])
            redis.call('PEXPIRE', key, 60000)
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;

    public SubmissionRateLimiter(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public long retryAfterSeconds(long userId) {
        String key = "poj:rate:submission:v1:" + userId;
        try {
            Long ms = redis.execute(CHECK, List.of(key), UUID.randomUUID().toString());
            if (ms != null) {
                return (ms + 999) / 1000;
            }
        } catch (DataAccessException ex) {
            log.warn("Submission limit unavailable userId={} error={}",
                    userId, ex.getClass().getSimpleName());
        }
        // 无法判断额度时保护判题资源，明确告知调用方服务暂时不可用。
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "暂时无法校验提交频率");
    }
}
```

把脚本拆开看。

1. [TIME](https://redis.io/docs/latest/commands/time/) 返回秒和这一秒内的微秒，两部分换算成毫秒。两个 Core 共用 Redis 的时间，避免各自机器时钟偏差。使用的是 Redis 服务器的墙上时间，仍需维护服务器时钟。
2. [ZREMRANGEBYSCORE](https://redis.io/docs/latest/commands/zremrangebyscore/) 清除已经离开长窗口的记录。Lua 里的双点号是字符串拼接，`'(' .. (now - window)` 正好生成前面练习的开区间。
3. 短窗口满时找最新的第 3 条，长窗口满时找最新的第 15 条。Redis 下标从 0 开始，所以取 limit - 1。WITHSCORES 返回成员和分数，Lua 数组从 1 开始，entry[2] 才是时间。用这条记录的时间加窗口长度再减 now，得到还需等待的毫秒数。
4. 两个窗口都允许才 ZADD。UUID 用来区分每次调用，不提供 HTTP 请求幂等。网络响应丢失后重新提交仍可能再占一次名额。拒绝时既不写新记录也不延长 TTL。
5. PEXPIRE 负责清理不活跃用户的 Key。真正划分窗口的是各条记录的时间。Java 中加 999 再整除 1000 是向上取整，剩 1ms 也提示等待 1 秒。
6. Redis 脚本执行期间不会穿插其他命令，但脚本出错不会像 MySQL 一样回滚已经执行的写入。脚本要短，并尽量在写入前完成判断。详见 [Redis 脚本执行语义](https://redis.io/docs/latest/develop/programmability/eval-intro/) 和 [Spring Data Redis 的脚本支持](https://docs.spring.io/spring-data/redis/reference/redis/scripting.html)。

## 四、在提交事务前拦截请求

打开 `controller/SubmissionController.java`，增加一个 import。

```java
import com.persimmon.pojbackend.service.SubmissionRateLimiter;
```

从原有的 `private final SubmissionService submissions;` 开始，一直替换到 create 方法的右大括号为止。保留下面的 listMine、getMine 和 userId 方法。

```java
    private final SubmissionService submissions;
    private final SubmissionRateLimiter limiter;

    public SubmissionController(SubmissionService submissions, SubmissionRateLimiter limiter) {
        this.submissions = submissions;
        this.limiter = limiter;
    }

    @PostMapping("/api/problems/{id}/submissions")
    public ResponseEntity<SubmissionCreatedVO> create(
            @PathVariable("id") @Positive long problemId,
            @Valid @RequestBody CreateSubmissionRequest request,
            JwtAuthenticationToken authentication) {
        long uid = userId(authentication);
        long wait = limiter.retryAfterSeconds(uid);
        if (wait > 0) {
            // 空响应体保留原有成功返回类型，重试时间放在标准响应头中。
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header("Retry-After", Long.toString(wait))
                    .build();
        }
        SubmissionCreatedVO result = submissions.create(uid, problemId, request);
        return ResponseEntity.created(URI.create("/api/submissions/" + result.id())).body(result);
    }
```

原先 Controller 调用 submissions.create 后，Spring 才进入 @Transactional 方法。现在请求被拒绝时还没到这一步，MySQL 不写 submission 和 judge_outbox，RabbitMQ 也不会产生对应的判题通知。反过来，Redis 放行记录无法随 MySQL 事务一起回滚，这就是开头选择按尝试计费的原因。

限流身份只能由服务端从已验证的 JWT 读取。不能让前端传 userId 决定用谁的额度。现有 Gateway 按 /api/** 路由，Core 才解析用户身份，直接访问 Core 也要受限。以后如果增加其他提交入口，要让所有入口走同一个限流方法。

| 响应 | 含义 | 调用方处理 |
| --- | --- | --- |
| 201 | 已写入提交与 Outbox | 保存返回的字符串 id，查询判题结果 |
| 429 | 已确定额度不足 | 读取 Retry-After 的整数秒数，倒计时后允许再次点击 |
| 503 | 无法完成限流校验等临时故障 | 提示稍后重试，避免自动重复 POST |

429 这里没有 JSON 正文，前端不要硬读 response.data.message。可参考 [HTTP 429 与 Retry-After](https://www.rfc-editor.org/rfc/rfc6585.html#section-4)。只学到这里也能编译，直接跳到第九节 9.1～9.2 验证，之后再回来实现榜单。

## 五、第五阶段，先把“通过一道题”定义成 SQL

假设数据库有四条提交。

| 用户 | 题目 | 状态 | 是否增加通过题数 |
| --- | --- | --- | --- |
| 7 | 101 | WA | 否 |
| 7 | 101 | AC | 是 |
| 7 | 101 | AC | 否，题号重复 |
| 7 | 102 | AC | 是 |

用户 7 的 AC 提交数是 3，通过题数是 2。先在本地 MySQL 手动执行下面的查询，以它作为核对 Redis 排名的依据。

```sql
USE poj;

SELECT user_id,
       COUNT(*) AS ac_submissions,
       COUNT(DISTINCT problem_id) AS solved
FROM submission
WHERE status = 'AC'
GROUP BY user_id
ORDER BY solved DESC, user_id DESC
LIMIT 10;
```

WHERE 先过滤出 AC，GROUP BY 把每个用户分开，COUNT(DISTINCT problem_id) 在每个用户内部对题号去重。即使两台 Judge 对不同提交同时回报了同一道题的 AC，也只贡献 1 分。原有 report 对同一份提交重试的幂等控制仍然保留。**同一份结果重复回报**与**两份不同提交都通过同一题**是两层不同的去重。

本章不用新表，已有 submission 足够重建历史排名。先看执行计划。

```sql
EXPLAIN
SELECT user_id, COUNT(DISTINCT problem_id) AS solved
FROM submission
WHERE status = 'AC'
GROUP BY user_id;

SHOW INDEX FROM submission;
```

第 4 版 SQL 已有 (status, id) 等索引。如果测试数据不多，本轮可以不新增索引。数据变多后，可把以下可选变更单独保存成 `POJbackend/sql/v7_submission_ranking.sql`，确认没有相同前缀的覆盖索引后执行一次。

```sql
USE poj;
CREATE INDEX idx_submission_status_user_problem
    ON submission(status, user_id, problem_id);
```

索引把状态、用户和题号放在一起，能覆盖本次聚合需要的列。再次 EXPLAIN 对比 key 和 Extra。小表走扫描也可能更便宜。新增索引会增加提交写入和判题状态变化的维护成本，不要删除判题领取用的旧索引。

### 为什么没有在 report 的 AC 分支直接 ZINCRBY？

- 每份 AC 都加一，会把上面用户 7 算成 3 分。
- 可以给每人维护一个 Set，SADD 题号返回 1 才 ZINCRBY，再用 Lua 保证两条 Redis 命令不被插入。但如果 MySQL 已经提交，进程还没写 Redis 就退出，仍会漏分。还要处理旧数据导入、Set 和 ZSet 同步恢复、判题结果更正。
- 当前学习项目可以容忍短暂延迟，用 SQL 计算绝对值，每次重建得到完整快照，Redis 丢失后也能恢复。代价是活跃期间每隔约 30 秒可能做一次聚合，首次访问比命中慢。**这是面向小题库的设计**。以后要秒级更新，可以在判题事务内写排行榜事件 Outbox，配合幂等消费和周期校准。

## 六、榜单接口、Mapper 和 VO

登录后请求 `GET /api/rankings?limit=10`。limit 默认 10，范围 1～100。返回前 N 名和登录者自己的名次，自己排在前 N 以外也能看到自己。无 AC 时 me 为 null。举例，用户 7 查询前 1 名。

```json
{
  "top": [
    { "rank": 1, "userId": "12", "displayName": "小林", "solved": 9 }
  ],
  "me": { "rank": 2, "userId": "7", "displayName": "用户#7", "solved": 2 }
}
```

用昵称展示，昵称为空时显示“用户#ID”，避免直接公开登录名。排名身份始终是 ID，同名用户也不会覆盖。返回 ID 仍为普通十进制字符串，前导零只用于 Redis 内部排序。

### 6.1 新建 mapper/RankingMapper.java

```java
package com.persimmon.pojbackend.mapper;

import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface RankingMapper {
    // 两列顺序与 record 构造参数一致。
    record Score(long userId, long solved) {}

    @Select("""
            SELECT user_id AS userId, COUNT(DISTINCT problem_id) AS solved
            FROM submission
            WHERE status = 'AC'
            GROUP BY user_id
            """)
    List<Score> scores();
}
```

这里没有 ORDER BY 和 LIMIT，排序交给 ZSet。只选前十会导致第 11 名及以后无法查到自己的名次。Score 是 Mapper 内部的统计结果，和向前端返回的 VO 分开。

### 6.2 新建 vo/RankingVO.java

```java
package com.persimmon.pojbackend.vo;

import java.util.List;

public record RankingVO(List<Entry> top, Entry me) {
    // 沿用 POJ 的字符串 ID，避免前端大整数精度问题。
    public record Entry(long rank, String userId, String displayName, long solved) {}
}
```

## 七、重建和读取排行榜

### 7.1 先认识三个 Key

| Key | 数据类型 | 用途 |
| --- | --- | --- |
| poj:rank:solved:v1 | ZSet | 正式榜单，TTL 30 秒 |
| poj:rank:solved:v1:tmp:随机标识 | ZSet | 暂存正在生成的榜单 |
| poj:lock:rank:solved:v1 | Redisson RLock | 多 Core 同时发现快照缺失时控制重建 |

本章没有定时任务。读请求发现榜单不存在，先获取上一章的 Redisson 锁，再查一次。还不存在才执行一次 MySQL 聚合。所有访问者共享同一份完整排名，limit 和当前用户 ID 不进入排行榜 Key。

**空榜也要缓存。** 如果没有任何人 AC，Redis 空集合不会作为一个可持续读取的 Key 留下来。给每份快照加一个固定的 `!empty` 成员，分数为 0。真实成员至少 1 分，所以它始终排在末尾，不会影响真实用户的逆序下标。返回时过滤它。用 ZCARD 查看人数时记得减 1。

### 7.2 新建 service/RankingService.java

先读 get 和 rebuildOrRead 两个方法，弄清楚什么时候查库。然后回头读两个脚本，最后看 toView 如何把 Redis 返回值变成 JSON。

```java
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
```

### 7.3 把脚本和 Java 连起来理解

**PUBLISH 写入脚本。** KEYS[1] 是正式 Key，KEYS[2] 是随机临时 Key。Java 每次放入一对“通过数、成员”，例如 `["9","000…012","2","000…007"]`。args.toArray() 会把它们传给 Redis 脚本的可变参数。Lua 下标从 1 开始，步长 2 正好取出每一对。先建占位成员并设置过期时间，再写入用户，最后用 [RENAME](https://redis.io/docs/latest/commands/rename/) 把临时 Key 变成正式 Key，临时 Key 上的 TTL 一并转移。

Lua 执行时其他客户端看不到脚本的中间步骤。为什么还用临时 Key？因为脚本运行错误并不会自动回滚之前的写入。临时 Key 让未完成的数据不会以正式名字出现。这里沿用项目的单节点 Redis，若以后迁移 Redis Cluster，需要让同一脚本操作的两个 Key 在同一个哈希槽。

**READ 读取脚本。** 一次取自己的名次、自己的分数和前 N 名，避免在多次网络请求之间榜单过期。Lua 中数字 0 为真，第一名的 pos=0 能正常加一。查不到成员时 Redis 在脚本里返回 false，所以用 0 表示未上榜。返回值统一用字符串，适配 StringRedisTemplate。

| Redis 返回给 Java 的列表 | Java 怎么处理 |
| --- | --- |
| [] | 没有快照，需要重建 |
| ["0","0"] | 已有空榜，不重建，top 为空且 me 为 null |
| ["2","2","000…012","9"] | 自己第 2 名，过 2 题。请求前一名时用户 12 排第 1，过 9 题 |

数组前两项是自己的信息，Java 的下标 2 和 3 是第一名的 ID、题数，4 和 5 是第二名。所以 `i / 2` 刚好是显示名次。toView 把当前用户与前 N 名的 ID 放进一个集合，一次 IN 查询取昵称，不会对 100 个人发 100 次 SELECT。**即使榜单命中，每次仍有一次用户资料查询**。要观察缓存是否命中，看 RANK_REBUILD 和聚合 SQL，不要只看有没有 SQL。

**适用范围。** READ 最多读 100 名，PUBLISH 却会在一个 Lua 脚本里遍历所有上榜用户。它只适用于当前小规模学习数据。大量用户会使 Redis 在执行脚本时无法及时处理限流等其他命令，可能超过已有 500ms 客户端超时。扩展时应在后台分批向临时 ZSet 写入，最后只用短脚本做版本检查与切换，或者采用增量更新。锁失效、网络暂停等情况下仍可能多建一次，不能把这个设计当作强一致的比赛结算系统。

## 八、新建 controller/RankingController.java

```java
package com.persimmon.pojbackend.controller;

import com.persimmon.pojbackend.service.RankingService;
import com.persimmon.pojbackend.vo.RankingVO;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class RankingController {
    private final RankingService rankings;

    public RankingController(RankingService rankings) {
        this.rankings = rankings;
    }

    @GetMapping("/api/rankings")
    public RankingVO get(
            @RequestParam(name = "limit", defaultValue = "10") @Min(1) @Max(100) int limit,
            JwtAuthenticationToken authentication) {
        long uid;
        try {
            uid = Long.parseLong(authentication.getToken().getSubject());
        } catch (NumberFormatException ex) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "令牌用户无效");
        }
        return rankings.get(uid, limit);
    }
}
```

现有 SecurityConfig 已要求普通业务接口登录，Gateway 已转发 /api/**，不用增加匿名放行规则或新路由。保留原有提交事务、判题回报和 Outbox 实现。这里用排名接口再一次演示了从 JWT 获取自己的身份。将来可以把两个 Controller 中重复的解析代码提取为公共组件。

## 九、联合实验，跟踪四次提交的去向

### 9.1 启动与准备

使用本地测试库。本节会真实提交代码并消耗 Docker 判题资源。准备一个测试账号和一道已发布的 A+B 题，题目输入为两个整数，输出它们的和。如果题意不同，自行替换下面的 Main 源码。为了直观看到 +1，优先选择该账号还没通过的题。若以前已通过，预期分数保持不变。

启动 MySQL、Eureka、RabbitMQ、Redis、Judge，确保 Judge 使用正常判题模式。停止旧 Core，在后端根目录打包。只做第四阶段时 Judge 可以稍后再启动。Gateway 可选，实验直连两个端口。

```powershell
Set-Location E:\Projects\POJ\POJbackend
docker exec poj-redis redis-cli PING
mvn -pl poj-core -DskipTests package
```

BUILD SUCCESS 后，在两个窗口分别从模块目录运行。

```powershell
Set-Location E:\Projects\POJ\POJbackend\poj-core
java -jar .\target\poj-core-0.0.1-SNAPSHOT.jar --server.port=8080
```

```powershell
Set-Location E:\Projects\POJ\POJbackend\poj-core
java -jar .\target\poj-core-0.0.1-SNAPSHOT.jar --server.port=8081
```

另开 PowerShell 窗口，后续代码在同一个窗口执行。脚本使用 .NET HttpClient 读取 429 响应头，兼容 Windows PowerShell 5.1 和 7。登录账号的令牌不打印到屏幕。

```powershell
$base = 'http://127.0.0.1:8080'
$cred = Get-Credential -Message '输入 POJ 测试账号和密码'
try {
    $body = @{ username = $cred.UserName; password = $cred.GetNetworkCredential().Password } | ConvertTo-Json -Compress
    $login = Invoke-RestMethod -Method Post -Uri "$base/api/auth/login" -ContentType 'application/json; charset=utf-8' -Body ([Text.Encoding]::UTF8.GetBytes($body)) -ErrorAction Stop
    if (-not $login.accessToken) { throw '登录响应缺少 accessToken' }
    $headers = @{ Authorization = "Bearer $($login.accessToken)" }
} finally {
    Remove-Variable cred, body, login -ErrorAction SilentlyContinue
}
$me = Invoke-RestMethod -Uri "$base/api/auth/me" -Headers $headers -ErrorAction Stop
$uid = $me.id
$problemId = [long](Read-Host '输入已发布的 A+B 题号')
$detail = Invoke-RestMethod -Uri "$base/api/problems/$problemId" -Headers $headers -ErrorAction Stop
Write-Output "用户 $uid，题号 $problemId，标题 $($detail.title)"
$rateKey = "poj:rate:submission:v1:$uid"
$rankKey = 'poj:rank:solved:v1'
Add-Type -AssemblyName System.Net.Http
$handler = [System.Net.Http.HttpClientHandler]::new()
$handler.UseProxy = $false
$client = [System.Net.Http.HttpClient]::new($handler)
$client.Timeout = [TimeSpan]::FromSeconds(12)
$client.DefaultRequestHeaders.Add('Authorization', $headers.Authorization)
```

先在 MySQL 记录基线，以下 7 和 101 换为上一步的用户 ID 和题号。保留同一个 MySQL 会话，后面会用到这几个变量。

```sql
USE poj;
SET @uid = 7;
SET @pid = 101;
SELECT COALESCE(MAX(id), 0) INTO @before_id FROM submission;
SELECT COUNT(DISTINCT problem_id) AS solved_before,
       COUNT(CASE WHEN problem_id = @pid THEN 1 END) AS target_ac_before
FROM submission
WHERE user_id = @uid AND status = 'AC';
```

### 9.2 两个实例共用限额

先确认题目要求和源码匹配。函数一次发四份请求，8080 和 8081 各两份。为避免把前一轮的额度算进来，脚本发现限流 Key 还在时会提醒你等它自然过期。无需删 Key 绕过规则。

```powershell
$source = @'
import java.util.Scanner;
public class Main {
    public static void main(String[] args) {
        Scanner in = new Scanner(System.in);
        System.out.println(in.nextLong() + in.nextLong());
    }
}
'@
$payload = @{ language = 'JAVA'; sourceCode = $source } | ConvertTo-Json -Compress

function Invoke-PojSubmissionBurst {
    $ttl = docker exec poj-redis redis-cli TTL $rateKey
    if ($LASTEXITCODE -ne 0 -or $ttl -ne '-2') {
        throw "请确认 Redis 正常并等待旧额度过期，当前 TTL=$ttl"
    }
    $pending = foreach ($port in 8080, 8081, 8080, 8081) {
        $uri = "http://127.0.0.1:$port/api/problems/$problemId/submissions"
        $content = [System.Net.Http.StringContent]::new($payload, [Text.Encoding]::UTF8, 'application/json')
        [pscustomobject]@{ Port = $port; Body = $content; Task = $client.PostAsync($uri, $content) }
    }
    foreach ($item in $pending) {
        $reply = $item.Task.GetAwaiter().GetResult()
        try {
            $submissionId = $null
            if ([int]$reply.StatusCode -eq 201) {
                $created = $reply.Content.ReadAsStringAsync().GetAwaiter().GetResult() | ConvertFrom-Json
                $submissionId = $created.id
            }
            [pscustomobject]@{
                Port = $item.Port
                HTTP = [int]$reply.StatusCode
                SubmissionId = $submissionId
                RetryAfter = [string]$reply.Headers.RetryAfter
            }
        } finally {
            $reply.Dispose()
            $item.Body.Dispose()
        }
    }
}
$results = @(Invoke-PojSubmissionBurst)
$results | Format-Table -AutoSize
docker exec poj-redis redis-cli ZCARD $rateKey
docker exec poj-redis redis-cli ZRANGE $rateKey 0 -1 WITHSCORES
```

预期三条 201，分别带不同的提交 ID，一条 429 带 RetryAfter，ZCARD 为 3。**被拒绝的未必是列表最后一行**，顺序由请求到达 Redis 的先后决定。若只有一个实例，改用四个 8080 也能测试规则，但无法验证跨进程共享。

再回到刚才的 MySQL 会话。当前项目 judge_outbox 的主键是 submission_id。

```sql
SELECT s.id, s.user_id, s.problem_id, s.status, o.state AS outbox_state
FROM submission s
LEFT JOIN judge_outbox o ON o.submission_id = s.id
WHERE s.user_id = @uid AND s.problem_id = @pid AND s.id > @before_id
ORDER BY s.id;
```

没有其他提交干扰时应有三行，与 HTTP 返回的三个 ID 对应。Outbox 可能已经从 PENDING 变成 SENT。429 请求没有 ID，也不会发出第四个任务。还没实现第五阶段的同学，可以先回第五节继续写，重新打包并启动两个 Core。刚才的历史 AC 也会进入排名，无需重新提交。

### 9.3 不用真的跑 15 份判题，验证长窗口

可选。下面用独立的实验 Key 模拟 15 条历史放行记录，分成五组，分别位于约 12、23、34、45、56 秒前。每组三条。最近 10 秒是空的，最近 60 秒恰好满了。**只调用限流脚本，不经过提交接口**。命令从后端根目录执行，直接从刚才编写的 Java 文本块提取脚本，不必维护第二份算法。

```powershell
Set-Location E:\Projects\POJ\POJbackend
$path = '.\poj-core\src\main\java\com\persimmon\pojbackend\service\SubmissionRateLimiter.java'
$java = Get-Content -LiteralPath $path -Raw -Encoding UTF8
$match = [regex]::Match($java, '(?s)"""(.*?)"""')
if (-not $match.Success) { throw '没有找到 Lua 文本块' }
# 删除 Lua 整行注释再合并换行，避免单行注释吞掉后面的命令。
$script = (($match.Groups[1].Value -split '\r?\n' | Where-Object { $_ -notmatch '^\s*--' }) -join ' ')
$lab = "poj:lab:17:$([guid]::NewGuid())"
$seed = "local t=redis.call('TIME') local now=t[1]*1000+math.floor(t[2]/1000) for i=1,15 do local age=12000+math.floor((i-1)/3)*11000 redis.call('ZADD',KEYS[1],now-age,tostring(i)) end return redis.call('EXPIRE',KEYS[1],60)"
docker exec poj-redis redis-cli EVAL $seed 1 $lab
docker exec poj-redis redis-cli EVAL $script 1 $lab testA
Start-Sleep -Seconds 5
docker exec poj-redis redis-cli EVAL $script 1 $lab testB
```

把最后四行连续执行。第一行返回 1 表示设置过期成功，第一次限流检查应返回接近 4000 的正数毫秒，第二次返回 0。因为最早的一组三条已经离开 60 秒窗口。脚本只会操作随机命名的临时 Key。

### 9.4 验证通过题数和历史重建

先在前端“我的提交”或刚才的 SQL 中查看三份判题结果。若是 WA、CE 等，先核对题面和源码。本章不修改判题结果。确认 AC 后执行下面的 SQL。

```sql
SELECT COUNT(DISTINCT problem_id) AS solved_after,
       COUNT(CASE WHEN problem_id = @pid THEN 1 END) AS target_ac_after
FROM submission
WHERE user_id = @uid AND status = 'AC';
```

若三份都是 AC，target_ac_after 应比以前多 3。此前没通过该题时 solved_after 只多 1，此前已经通过时 solved_after 不变。排行榜要对齐 solved_after。

```powershell
function Get-PojRanking {
    param([int]$Port = 8080, [int]$Limit = 10)
    Invoke-RestMethod -Uri "http://127.0.0.1:$Port/api/rankings?limit=$Limit" -Headers $headers -ErrorAction Stop
}
$board = Get-PojRanking
$board.top | Format-Table -AutoSize
$board.me
docker exec poj-redis redis-cli TTL $rankKey
docker exec poj-redis redis-cli ZRANGE $rankKey 0 9 REV WITHSCORES
$member = ([long]$uid).ToString('D19', [Globalization.CultureInfo]::InvariantCulture)
docker exec poj-redis redis-cli ZSCORE $rankKey $member
docker exec poj-redis redis-cli ZREVRANK $rankKey $member
(Get-PojRanking -Port 8081 -Limit 1).me
```

若榜单上次构建时还有判题未结束，请在全部 AC 后等待 31 秒再读。检查 Redis 的 ZSCORE 与 SQL 相同、ZREVRANK 加一等于 me.rank。limit=1 只影响 top，第二名以后的用户依然可以查到 me。Redis 原始输出里可能出现 !empty，接口中不应出现。换一个从未通过题的账号登录时，me 应为 null。

模拟 Redis 丢失这一份可重建的榜单，下面只清理本地学习环境的正式排名 Key，别删锁、别清库。若不想删除，也可以等它自然过期。

```powershell
docker exec poj-redis redis-cli DEL $rankKey
$first = Get-PojRanking -Port 8081
$second = Get-PojRanking -Port 8080
$first.me
$second.me
docker exec poj-redis redis-cli TTL $rankKey
```

在无其他流量时，8081 应出现一次 RANK_REBUILD，8080 直接读快照。历史 AC 自动恢复。没有新增判题结果时两次自己的名次和分数应相同。如果用户名显示为“用户#7”，说明昵称为空，这是预期行为。

### 9.5 收尾和排查

```powershell
$client.Dispose()
Remove-Variable client, handler, headers -ErrorAction SilentlyContinue
```

| 现象 | 优先检查 |
| --- | --- |
| 四次都是 201 | 两实例是否都已更新，是否使用同一用户、同一 Redis 数据库，实际到达是否跨了十秒 |
| 429 比预期多 | 账号还有旧额度，或另一个设备也在提交。检查 ZRANGE WITHSCORES |
| 401 | JWT 过期，重新登录并重新创建 HttpClient |
| 503 | 先直连 Core，检查 Redis 连接、限流告警、排行榜聚合错误以及锁竞争；经 Gateway 时再看是否触发熔断 |
| 一直没有名次 | 查看最终状态是否为 AC、登录账号 ID、快照 TTL 和 RANK_REBUILD 日志 |
| 排名正确但每次都有 SQL | 区分昵称批量查询和 submission 聚合，只有后者应在重建时出现 |
| 同分名次看起来不同 | 比较 SQL 的 user_id DESC 与 Redis 内 19 位成员，不要用未补零的 ID 查询 |

## 十、把前三阶段的知识连起来

两个场景都使用 ZSet，选错成员就会出错。限流若把用户 ID 当成员，同一用户的请求会不断覆盖上一条。排行榜若把提交 ID 当成员，同一用户会占据很多位置。先决定“哪两条数据算同一条”，再决定怎样排序。

再比较 Lua 和 Redisson。限流只需要 Redis 内部的几条命令，Lua 能原子完成。排行榜需要一次 MySQL 聚合，Redisson 负责协调发起查询的 Core，Lua 负责把一次 Redis 读取或发布做完整。二者都无法让 MySQL 和 Redis 自动形成同一个事务。本章通过明确的计费规则、可重建的统计结果和有限的刷新周期处理这个边界。
