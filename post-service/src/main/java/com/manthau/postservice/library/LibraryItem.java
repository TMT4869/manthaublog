package com.manthau.postservice.library;

import com.manthau.postservice.post.list.PostSummaryDto;

import java.time.Instant;

/** @param at when the reader saved the post, or last read it */
public record LibraryItem(PostSummaryDto post, Instant at) {}
