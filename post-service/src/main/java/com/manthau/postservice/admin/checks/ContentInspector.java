package com.manthau.postservice.admin.checks;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.net.URI;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Reads the rendered HTML of a post: prose word count and links to other sites. */
final class ContentInspector {

    private ContentInspector() {}

    /** Words of prose; code blocks are not counted. */
    static int wordCount(String html) {
        Document doc = Jsoup.parseBodyFragment(html == null ? "" : html);
        doc.select("pre").remove();
        String text = doc.body().text().trim();
        if (text.isEmpty()) return 0;
        int words = 0;
        for (String token : text.split("\\s+")) {
            if (token.codePoints().anyMatch(Character::isLetterOrDigit)) words++;
        }
        return words;
    }

    /**
     * Distinct http(s) links and images whose host is not one of {@code internalHosts}
     * (subdomains included). Relative links, anchors and mailto are internal.
     */
    static List<String> externalLinks(String html, Set<String> internalHosts) {
        Document doc = Jsoup.parseBodyFragment(html == null ? "" : html);
        Set<String> found = new LinkedHashSet<>();
        for (Element e : doc.select("a[href], img[src], iframe[src], video[src], source[src]")) {
            String url = e.hasAttr("href") ? e.attr("href") : e.attr("src");
            if (isExternal(url.trim(), internalHosts)) found.add(url.trim());
        }
        return List.copyOf(found);
    }

    private static boolean isExternal(String url, Set<String> internalHosts) {
        String host;
        try {
            URI uri = URI.create(url.startsWith("//") ? "https:" + url : url);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) return false;
            host = uri.getHost();
        } catch (IllegalArgumentException e) {
            return false; // not a usable URL, nothing to visit
        }
        if (host == null) return false;
        String h = host.toLowerCase(Locale.ROOT);
        return internalHosts.stream().noneMatch(i -> h.equals(i) || h.endsWith("." + i));
    }
}
