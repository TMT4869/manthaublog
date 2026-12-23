package com.manthau.postservice.shared.util;

public final class ReadingTimeUtils {

    private static final int WORDS_PER_MINUTE = 200;

    private ReadingTimeUtils() {}

    public static int estimate(String content) {
        if (content == null || content.isBlank()) return 0;
        return (int) Math.max(1, Math.ceil((double) WordCount.of(content) / WORDS_PER_MINUTE));
    }
}
