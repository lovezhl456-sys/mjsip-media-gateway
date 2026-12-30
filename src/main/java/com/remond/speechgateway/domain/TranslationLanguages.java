package com.remond.speechgateway.domain;

import java.util.Set;

public record TranslationLanguages(String source, String target) {
    private static final Set<String> SUPPORTED = Set.of(
            "zh", "en", "ja", "ko", "de", "fr", "es", "ru", "it", "pt", "tr", "el", "id", "ms");
    public static final TranslationLanguages DEFAULT = new TranslationLanguages("en", "zh");

    public TranslationLanguages {
        if (source == null || target == null || !SUPPORTED.contains(source) || !SUPPORTED.contains(target)
                || source.equals(target)) {
            throw new IllegalArgumentException("同传需要两种不同的受支持语言");
        }
    }

    public static TranslationLanguages fromSipHeader(String value) {
        String[] parts = value.split(",", -1);
        if (parts.length != 2) {
            throw new IllegalArgumentException("无效的 X-Mjsip-Translation");
        }
        return new TranslationLanguages(parts[0].trim(), parts[1].trim());
    }
}
