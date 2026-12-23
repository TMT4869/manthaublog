package com.manthau.postservice.shared.util;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class WordCountTest {

    @Test
    void countsSpacedLanguagesByWord() {
        assertThat(WordCount.of("Học Go trong 30 ngày - don't, really-good https://a.b/c?d=1")).isEqualTo(8);
        assertThat(WordCount.of("한국어는 띄어 씁니다")).isEqualTo(3);
        assertThat(WordCount.of(" - … ")).isZero();
        assertThat(WordCount.of(null)).isZero();
    }

    @Test
    void countsTwoJapaneseOrChineseCharactersAsAWord() {
        assertThat(WordCount.of("コーヒーを飲みます。")).isEqualTo(5); // 9 characters, without the full stop
        assertThat(WordCount.of("ｺｰﾋｰ")).isEqualTo(2);
        assertThat(WordCount.of("我喜欢喝茶。")).isEqualTo(3);
        assertThat(WordCount.of("日々、")).isEqualTo(1);
    }

    @Test
    void countsMixedText() {
        // "Tokyo", "Spring Boot", "4" and 7 Japanese characters
        assertThat(WordCount.of("Tokyoの朝、Spring Boot 4を使います")).isEqualTo(8);
    }

    @Test
    void readingTimeFollowsTheWords() {
        assertThat(ReadingTimeUtils.estimate("word ".repeat(400))).isEqualTo(2);
        assertThat(ReadingTimeUtils.estimate("あ".repeat(1200))).isEqualTo(3);
        assertThat(ReadingTimeUtils.estimate("---")).isEqualTo(1);
        assertThat(ReadingTimeUtils.estimate(" ")).isZero();
    }
}
