package com.persimmon.pojbackend.vo;

import java.util.List;

public record RankingVO(List<Entry> top, Entry me) {
    // 沿用 POJ 的字符串 ID，避免前端大整数精度问题。
    public record Entry(long rank, String userId, String displayName, long solved) {}
}
