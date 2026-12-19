package com.manthau.postservice.admin.checks;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequiredArgsConstructor
public class ReviewChecksController {

    private final ReviewChecksHandler handler;

    @GetMapping("/api/admin/posts/{id}/checks")
    public ReviewChecksDto checks(@PathVariable UUID id) {
        return handler.handle(id);
    }
}
