package com.persimmon.pojbackend.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@TableName("submission")
public class Submission {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long problemId;
    private Long userId;
    private String language;
    private String sourceCode;
    private String status;
    private LocalDateTime createdAt;
    private String judgeClaimToken;
}
