package com.manthau.authservice.adapter.in.web;

import org.springframework.http.HttpStatus;

/** Common error shape (RFC 9457 names). {@code message} stays for current clients. */
record ErrorBody(int status, String title, String detail, String message) {

    static ErrorBody of(HttpStatus status, String message) {
        return new ErrorBody(status.value(), status.getReasonPhrase(), message, message);
    }
}
