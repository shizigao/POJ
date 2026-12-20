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
