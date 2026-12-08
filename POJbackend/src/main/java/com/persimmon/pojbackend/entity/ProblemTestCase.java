package com.persimmon.pojbackend.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@TableName("problem_test_case")
public class ProblemTestCase {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long problemId;
    private Integer caseNo;
    private Boolean isSample;
    private String inputData;
    private String expectedOutput;
}
