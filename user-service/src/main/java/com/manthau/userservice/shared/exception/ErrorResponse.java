package com.manthau.userservice.shared.exception;

import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@Builder
public class ErrorResponse {
    private int status;
    private String error;
    private String message;
    /** RFC 9457 names, same as the ProblemDetail services. error/message stay for current clients. */
    private String title;
    private String detail;
    private LocalDateTime timestamp;
}