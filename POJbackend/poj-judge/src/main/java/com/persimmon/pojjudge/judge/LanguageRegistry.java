package com.persimmon.pojjudge.judge;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
public class LanguageRegistry {
    private final Map<String, JudgeLanguage> strategies;

    public LanguageRegistry(List<JudgeLanguage> languages) {
        Map<String, JudgeLanguage> entries = new HashMap<>();
        for (JudgeLanguage language : languages) {
            if (entries.putIfAbsent(language.code(), language) != null) {
                throw new IllegalStateException("Duplicate language: " + language.code());
            }
        }
        if (!entries.containsKey("JAVA")) {
            throw new IllegalStateException("Missing JAVA strategy");
        }
        strategies = Map.copyOf(entries);
    }

    public JudgeLanguage find(String code) {
        return code == null ? null : strategies.get(code);
    }

    public List<String> images() {
        return strategies.values().stream()
                .map(JudgeLanguage::image).distinct().sorted().toList();
    }
}
