package com.persimmon.pojbackend.judge;

/**
 * 表示一次判题的最终结果。Worker 使用枚举名作为数据库中的终态字符串。
 * PENDING 和 RUNNING 是任务处理状态，由提交服务和数据库更新语句管理。
 */
public enum JudgeVerdict {
    /** Accepted，整份提交通过全部测试用例。 */
    AC,
    /** Wrong Answer，正常运行后的输出与预期不符，或输出无法解码为 UTF-8。 */
    WA,
    /** Compilation Error，编译失败或编译阶段超出资源限制。 */
    CE,
    /** Runtime Error，运行容器非零退出或因内存不足被终止。 */
    RE,
    /** Time Limit Exceeded，用例的容器运行时长超过题目限制。 */
    TLE,
    /** Output Limit Exceeded，运行时任一输出流超过字节上限。 */
    OLE,
    /** 判题所需数据缺失、任务超出恢复阈值或执行环节发生系统故障。 */
    SYSTEM_ERROR
}
