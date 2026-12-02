package com.home.playoffs;

import org.springframework.http.HttpStatus;

/**
 * A failure in the NFL Playoffs section whose message is safe to show the
 * player. {@link PlayoffExceptionHandler} turns it into {"message": ...}.
 */
public class PlayoffException extends RuntimeException {

    private final HttpStatus status;

    public PlayoffException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus getStatus() { return status; }

    static PlayoffException badRequest(String message) {
        return new PlayoffException(HttpStatus.BAD_REQUEST, message);
    }

    static PlayoffException notFound(String message) {
        return new PlayoffException(HttpStatus.NOT_FOUND, message);
    }
}
