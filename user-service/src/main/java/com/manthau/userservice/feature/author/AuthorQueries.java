package com.manthau.userservice.feature.author;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Decides whose profile is public. Reads the database every time, so an edit shows on the next page load. */
@Repository
@RequiredArgsConstructor
public class AuthorQueries {

    /** An author always has a public page, an administrator only once they have published something. */
    private static final String IS_PUBLIC = """
            (p.status = 'ACTIVE' AND (r.role = 'AUTHOR' OR (r.role = 'ADMIN' AND p.posts_count > 0)))""";

    private static final String FROM = " FROM user_profiles p LEFT JOIN account_roles r ON r.user_id = p.id ";

    private static final String SELECT = """
            SELECT p.id, p.username, p.display_name, p.bio, p.avatar_url, p.website, p.location,
                   p.posts_count, p.created_at, p.status = 'BANNED' AS banned""" + FROM;

    private static final String LISTED = " WHERE " + IS_PUBLIC + " AND p.posts_count > 0 ";

    private final JdbcClient jdbc;

    /** Author of a post. username is null when they have no public page to link to. */
    public record PostAuthor(UUID id, String username, String displayName, String avatarUrl) {}

    /** Authors with published posts, by name. */
    public AuthorPage list(int page, int size) {
        long total = jdbc.sql("SELECT count(*)" + FROM + LISTED).query(Long.class).single();
        List<AuthorDto> content = jdbc.sql(SELECT + LISTED + "ORDER BY lower(p.display_name), p.id LIMIT :size OFFSET :offset")
                .param("size", size).param("offset", (long) page * size)
                .query(AuthorDto.class).list();
        int pages = Math.ceilDiv((int) Math.min(total, Integer.MAX_VALUE), size);
        return new AuthorPage(content, page, size, total, pages, page >= pages - 1);
    }

    public List<AuthorDto> byIds(Collection<UUID> ids) {
        if (ids.isEmpty()) return List.of();
        return jdbc.sql(SELECT + "WHERE p.id IN (:ids) AND " + IS_PUBLIC).param("ids", ids)
                .query(AuthorDto.class).list();
    }

    /** Administrators also see banned authors, to be able to unban them. */
    public Optional<AuthorDto> find(String username, boolean viewerIsAdmin) {
        return jdbc.sql(SELECT + "WHERE p.username = :username AND (" + IS_PUBLIC
                        + " OR (:admin AND p.status <> 'DELETED' AND r.role IN ('AUTHOR', 'ADMIN')))")
                .param("username", username).param("admin", viewerIsAdmin)
                .query(AuthorDto.class).optional();
    }

    public List<PostAuthor> postAuthors(Collection<UUID> ids) {
        if (ids.isEmpty()) return List.of();
        return jdbc.sql("SELECT p.id, CASE WHEN " + IS_PUBLIC + " THEN p.username END AS username, "
                        + "p.display_name, p.avatar_url" + FROM + "WHERE p.id IN (:ids)")
                .param("ids", ids)
                .query(PostAuthor.class).list();
    }
}
