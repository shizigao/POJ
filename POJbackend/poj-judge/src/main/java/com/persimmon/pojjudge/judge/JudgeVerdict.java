package com.persimmon.pojjudge.judge;

/**
 * 判题终态。枚举名会作为 HTTP 回报的 status 值，需与 Core 的判题终态保持一致。
 */
public enum JudgeVerdict {
    AC,
    WA,
    CE,
    RE,
    TLE,
    OLE,
    SYSTEM_ERROR
}
