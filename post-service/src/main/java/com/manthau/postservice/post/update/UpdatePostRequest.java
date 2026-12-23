package com.manthau.postservice.post.update;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.List;

public record UpdatePostRequest(
        @NotBlank @Size(max = 255) String title,
        @NotBlank String content,
        @Size(max = 500) String excerpt,
        @Size(max = 500) String coverImageUrl,
        @NotBlank String categorySlug,
        @Size(max = 5) List<@NotBlank @Size(max = 50) String> tags,
        @Pattern(regexp = "[a-z]{2,3}", message = "Must be a lowercase language code") String language
) {}
