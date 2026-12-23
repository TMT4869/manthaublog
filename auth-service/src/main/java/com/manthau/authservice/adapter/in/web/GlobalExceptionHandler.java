package com.manthau.authservice.adapter.in.web;

import lombok.extern.slf4j.Slf4j;
import com.manthau.authservice.application.exception.ApplicationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.stream.Collectors;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(ApplicationException.class)
    ResponseEntity<ErrorBody> handle(ApplicationException ex) {
        HttpStatus status = switch (ex.getErrorCode()) {
            case NOT_FOUND    -> HttpStatus.NOT_FOUND;
            case CONFLICT     -> HttpStatus.CONFLICT;
            case UNAUTHORIZED -> HttpStatus.UNAUTHORIZED;
            case FORBIDDEN    -> HttpStatus.FORBIDDEN;
            case BAD_REQUEST  -> HttpStatus.BAD_REQUEST;
        };
        return ResponseEntity.status(status).body(ErrorBody.of(status, ex.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<ErrorBody> handle(MethodArgumentNotValidException ex) {
        String message = ex.getBindingResult().getFieldErrors().stream()
                .map(FieldError::getDefaultMessage)
                .collect(Collectors.joining(", "));
        return ResponseEntity.badRequest().body(ErrorBody.of(HttpStatus.BAD_REQUEST, message));
    }

    /** Malformed JSON, an unknown role, an id that is not a UUID. */
    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<ErrorBody> handleUnreadable(Exception ex) {
        return ResponseEntity.badRequest().body(ErrorBody.of(HttpStatus.BAD_REQUEST, "Invalid request"));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ErrorBody> handle(Exception ex) {
        log.error("Unhandled exception", ex);
        return ResponseEntity.internalServerError()
                .body(ErrorBody.of(HttpStatus.INTERNAL_SERVER_ERROR, "Internal server error"));
    }
}
