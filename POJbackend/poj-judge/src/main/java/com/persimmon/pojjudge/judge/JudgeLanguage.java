package com.persimmon.pojjudge.judge;

public interface JudgeLanguage {
    String code();          // 与数据库 language 一致
    String image();         // 只能来自服务端配置
    String sourceName();    // 固定源码名，不接收用户传入的路径
    String artifactName();  // 准备阶段输出的文件名
    String compileScript(); // 成功时标准输出只能包含产物的原始字节
    String runScript();     // 从 /stdin.txt 读入，标准输出为答案

    // 只有直接启动本地机器码的策略需要额外的执行目录。
    default boolean needsExecDir() {
        return false;
    }
}
