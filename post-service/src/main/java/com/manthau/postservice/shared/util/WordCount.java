package com.manthau.postservice.shared.util;

/** Counts words, also in Japanese and Chinese, which put no spaces between them. */
public final class WordCount {

    /** Rough length of a Japanese or Chinese word: 300 words are 600 characters. */
    private static final int CHARACTERS_PER_WORD = 2;

    private WordCount() {}

    public static int of(String text) {
        if (text == null) return 0;
        int words = 0;
        int characters = 0;
        boolean inWord = false;
        for (int c : text.codePoints().toArray()) {
            boolean unspaced = isUnspaced(c);
            if (unspaced) characters++;
            if (unspaced || Character.isWhitespace(c) || isCjkPunctuation(c)) {
                inWord = false;
            } else if (!inWord && Character.isLetterOrDigit(c)) {
                inWord = true;
                words++;
            }
        }
        return words + (characters + CHARACTERS_PER_WORD - 1) / CHARACTERS_PER_WORD;
    }

    private static boolean isUnspaced(int c) {
        return switch (Character.UnicodeScript.of(c)) {
            case HAN, HIRAGANA, KATAKANA -> true;
            default -> c == 'ー' || c == 'ｰ'; // long vowel marks belong to no single script
        };
    }

    private static boolean isCjkPunctuation(int c) {
        return Character.UnicodeBlock.of(c) == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION;
    }
}
