package com.manthau.postservice.tag.list;

import com.manthau.postservice.tag.domain.TagRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@RequiredArgsConstructor
public class ListTagsHandler {

    private final TagRepository tagRepository;

    @Transactional(readOnly = true)
    public List<TagCount> handle() {
        return tagRepository.findMostUsed(Limit.of(20));
    }
}
