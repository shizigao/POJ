package com.persimmon.pojjudge.judge;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class JavaLanguage implements JudgeLanguage {
    private final String image;

    public JavaLanguage(@Value("${poj.judge.image}") String image) {
        this.image = image;
    }

    @Override public String code() { return "JAVA"; }
    @Override public String image() { return image; }
    @Override public String sourceName() { return "Main.java"; }
    @Override public String artifactName() { return "program.jar"; }

    @Override
    public String compileScript() {
        return """
                mkdir /tmp/classes || exit 70
                /opt/java/openjdk/bin/javac -encoding UTF-8 -proc:none -d /tmp/classes /Main.java || exit 65
                test -f /tmp/classes/Main.class || exit 65
                /opt/java/openjdk/bin/jar --create --file /tmp/program.jar -C /tmp/classes . || exit 70
                exec /bin/cat /tmp/program.jar
                """;
    }

    @Override
    public String runScript() {
        return """
                exec /opt/java/openjdk/bin/java -Dfile.encoding=UTF-8 -XX:ActiveProcessorCount=1 -XX:-UsePerfData -Xms8m -cp /program.jar Main < /stdin.txt
                """;
    }
}
