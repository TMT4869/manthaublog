package com.manthau.postservice.library;

import com.manthau.postservice.shared.exception.BadRequestException;

import java.time.DateTimeException;
import java.time.Instant;
import java.util.UUID;

/** Position after an entry: newest first, the post id breaks ties. */
record LibraryCursor(Instant at, UUID postId) {

    static LibraryCursor parse(String value) {
        try {
            String[] parts = value.split("_", 2);
            return new LibraryCursor(Instant.parse(parts[0]), UUID.fromString(parts[1]));
        } catch (DateTimeException | IllegalArgumentException | ArrayIndexOutOfBoundsException e) {
            throw new BadRequestException("Invalid cursor");
        }
    }

    @Override
    public String toString() {
        return at + "_" + postId;
    }
}
