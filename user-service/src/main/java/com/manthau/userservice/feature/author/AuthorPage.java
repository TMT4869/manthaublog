package com.manthau.userservice.feature.author;

import java.util.List;

public record AuthorPage(List<AuthorDto> content, int page, int size, long totalElements, int totalPages, boolean last) {}
