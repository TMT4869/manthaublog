package com.manthau.postservice.admin.checks;

import com.manthau.postservice.infrastructure.markdown.MarkdownRendererImpl;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class ContentInspectorTest {

    private final MarkdownRendererImpl md = new MarkdownRendererImpl();

    @Test
    void countsProseWordsButNotCodeOrMarkup() {
        String html = md.render("""
                # Học Go trong 30 ngày

                Some **bold** text, a [link](https://example.com) - and *more*.

                ```go
                func main() { fmt.Println("not counted at all") }
                ```
                """);
        // "Học Go trong 30 ngày" = 5, "Some bold text, a link and more." = 7 ("-" is not a word)
        assertThat(ContentInspector.wordCount(html)).isEqualTo(12);
        assertThat(ContentInspector.wordCount(md.render("## 朝\n\n" + "静かな朝です。".repeat(100)))).isEqualTo(301);
        assertThat(ContentInspector.wordCount("")).isZero();
        assertThat(ContentInspector.wordCount(null)).isZero();
    }

    @Test
    void reportsEachExternalLinkOnceAndIgnoresInternalOnes() {
        String html = md.render("""
                [a](https://example.com/x) [again](https://example.com/x) ![img](http://cdn.other.org/a.png)
                [own](https://manthaublog.com/p/x) [sub](https://media.manthaublog.com/a.png)
                [local](http://localhost:9000/media/a.png) [rel](/p/other) [anchor](#top)
                [mail](mailto:a@b.c) [js](javascript:alert(1)) <https://auto.link.io>

                <a href='//protocol.relative.net/x'>raw html</a>
                """);
        assertThat(ContentInspector.externalLinks(html, Set.of("manthaublog.com", "localhost")))
                .containsExactly("https://example.com/x", "http://cdn.other.org/a.png",
                        "https://auto.link.io", "//protocol.relative.net/x");
    }

    @Test
    void brokenUrlsAreNotLinks() {
        assertThat(ContentInspector.externalLinks("<a href=\"http://exa mple.com\">x</a>", Set.of())).isEmpty();
    }
}
