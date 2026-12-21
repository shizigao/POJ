package com.persimmon.pojjudge.judge;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class CppLanguage implements JudgeLanguage {
    private final String image;

    public CppLanguage(@Value("${poj.judge.cpp-image}") String image) {
        this.image = image;
    }

    @Override public String code() { return "CPP"; }
    @Override public String image() { return image; }
    @Override public String sourceName() { return "main.cpp"; }
    @Override public String artifactName() { return "program.bin"; }
    @Override public boolean needsExecDir() { return true; }

    @Override
    public String compileScript() {
        return """
                command -v g++ >/dev/null || exit 70
                g++ -std=c++17 -O2 -pipe /main.cpp -o /tmp/program.bin || exit 65
                test -s /tmp/program.bin || exit 70
                exec /bin/cat /tmp/program.bin
                """;
    }

    @Override
    public String runScript() {
        return """
                cp /program.bin /poj-exec/main || exit 70
                chmod 500 /poj-exec/main || exit 70
                exec /poj-exec/main < /stdin.txt
                """;
    }
}
