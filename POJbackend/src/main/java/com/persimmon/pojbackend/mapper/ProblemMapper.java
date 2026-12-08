package com.persimmon.pojbackend.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.persimmon.pojbackend.entity.Problem;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface ProblemMapper extends BaseMapper<Problem> {}
