package com.persimmon.pojjudge.judge;

import com.persimmon.pojjudge.dto.JudgeTask;
import java.util.List;
import java.util.UUID;

// 在 IDEA 点 main 运行。只用本文件中的固定测试数据，不连 Core、数据库或队列。
public class MultiLanguageSmoke {
    public static void main(String[] args) throws Exception {
        String worker = "local-smoke";
        LanguageRegistry registry = new LanguageRegistry(List.of(
                new JavaLanguage("eclipse-temurin:21-jdk-jammy"),
                new CppLanguage("gcc:14-trixie"),
                new PythonLanguage("python:3.12-slim-bookworm")));
        DockerJudge judge = new DockerJudge(new DockerRunner(worker), registry,
                "./target/language-smoke", worker, false);
        // 手动 new 的对象不会由 Spring 执行生命周期回调。
        judge.initialize();
        try {
            verify(judge, "JAVA", """
                    import java.util.Scanner;
                    public class Main {
                        public static void main(String[] args) {
                            Scanner in = new Scanner(System.in);
                            System.out.println(in.nextLong() + in.nextLong());
                        }
                    }
                    """, JudgeVerdict.AC);
            verify(judge, "CPP", """
                    #include <iostream>
                    int main() {
                        long long a, b;
                        std::cin >> a >> b;
                        std::cout << a + b << std::endl;
                        return 0;
                    }
                    """, JudgeVerdict.AC);
            verify(judge, "PYTHON", """
                    a, b = map(int, input().split())
                    print(a + b)
                    """, JudgeVerdict.AC);
            verify(judge, "PYTHON", "if True print(1)", JudgeVerdict.CE);
        } finally {
            judge.close();
        }
    }

    private static void verify(DockerJudge judge, String language, String source,
                               JudgeVerdict expected) throws Exception {
        JudgeTask task = new JudgeTask("1", UUID.randomUUID(), "1", language, source,
                3000, 256, List.of(
                new JudgeTask.TestCase(1, "1 2\n", "3\n"),
                new JudgeTask.TestCase(2, "-5 2\n", "-3\n")));
        JudgeVerdict actual = judge.evaluate(task);
        System.out.println(language + " expected=" + expected + " actual=" + actual);
        if (actual != expected) {
            throw new AssertionError("Unexpected verdict for " + language);
        }
    }
}
