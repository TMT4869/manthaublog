package com.manthau.postservice.tag.list;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequiredArgsConstructor
public class ListTagsController {

    private final ListTagsHandler handler;

    @GetMapping("/api/tags")
    public List<TagCount> listTags() {
        return handler.handle();
    }
}
