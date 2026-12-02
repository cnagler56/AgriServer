package com.home.playoffs;

import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Turns {@link PlayoffException} into {"message": ...} for every playoffs
 * controller. Spring Boot hides exception messages by default, so without this
 * players would only see a bare status code.
 */
@RestControllerAdvice(basePackages = "com.home.playoffs")
public class PlayoffExceptionHandler {

    @ExceptionHandler(PlayoffException.class)
    public ResponseEntity<Map<String, String>> onPlayoffError(PlayoffException e) {
        return ResponseEntity.status(e.getStatus()).body(Map.of("message", e.getMessage()));
    }
}
