package com.manthau.postservice.library;

import java.util.List;

/** @param nextCursor pass it back as {@code cursor} for the next page; null on the last page */
public record LibraryPage(List<LibraryItem> items, String nextCursor) {}
