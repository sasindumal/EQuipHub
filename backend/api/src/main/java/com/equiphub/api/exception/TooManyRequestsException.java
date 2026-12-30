package com.equiphub.api.exception;

import lombok.Getter;

import java.time.Duration;

@Getter
public class TooManyRequestsException extends RuntimeException {

    private final long retryAfterSeconds;

    public TooManyRequestsException(Duration retryAfter) {
        super("Too many attempts. Please try again in " + Math.max(1, (retryAfter.toSeconds() + 59) / 60) + " minute(s).");
        this.retryAfterSeconds = Math.max(1, retryAfter.toSeconds());
    }
}
