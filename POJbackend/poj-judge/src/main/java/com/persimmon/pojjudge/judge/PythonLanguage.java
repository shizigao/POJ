package com.persimmon.pojjudge.judge;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class PythonLanguage implements JudgeLanguage {
    private final String image;

    public PythonLanguage(@Value("${poj.judge.python-image}") String image) {
        this.image = image;
    }

    @Override public String code() { return "PYTHON"; }
    @Override public String image() { return image; }
    @Override public String sourceName() { return "main.py"; }
    @Override public String artifactName() { return "program.pyc"; }

    @Override
    public String compileScript() {
        return """
                command -v python3 >/dev/null || exit 70
                python3 -I -B -c 'import py_compile,sys; py_compile.compile(sys.argv[1], cfile=sys.argv[2], doraise=True)' /main.py /tmp/program.pyc || exit 65
                test -s /tmp/program.pyc || exit 70
                exec /bin/cat /tmp/program.pyc
                """;
    }

    @Override
    public String runScript() {
        return """
                exec python3 -I -B -X utf8 /program.pyc < /stdin.txt
                """;
    }
}
