package com.home.playoffs;

import org.springframework.http.HttpStatus;

/** A sign-in / sign-up failure whose message is safe to show the player. */
public class PlayoffAuthException extends RuntimeException {

    private final HttpStatus status;

    public PlayoffAuthException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus getStatus() { return status; }
}
