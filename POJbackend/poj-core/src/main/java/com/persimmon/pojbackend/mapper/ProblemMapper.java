package com.persimmon.pojbackend.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.persimmon.pojbackend.entity.Problem;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ProblemMapper extends BaseMapper<Problem> {

    @Select("SELECT status FROM problem WHERE id = #{id} FOR UPDATE")
    String selectStatusForUpdate(@Param("id") long id);
}
