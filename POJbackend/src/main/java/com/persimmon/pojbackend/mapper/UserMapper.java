package com.persimmon.pojbackend.mapper;


import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.persimmon.pojbackend.entity.User;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface UserMapper extends BaseMapper<User> {
}