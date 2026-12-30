package com.equiphub.api.security;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Locale;

/** Limits on the endpoints that anyone can call without logging in. */
@Component
@RequiredArgsConstructor
public class AuthRateLimits {

    private static final Duration WINDOW = Duration.ofMinutes(15);
    private static final int LOGINS_PER_ACCOUNT_AND_ADDRESS = 10;
    /** Higher than the limit above, so that one person cannot easily lock someone else out. */
    private static final int LOGINS_PER_ACCOUNT = 50;
    private static final int RESET_EMAILS_PER_ACCOUNT = 3;

    private final RateLimiter limiter;

    /** Generous by default: a whole campus can share one address. */
    @Value("${app.rate-limit.per-address:200}")
    private int perAddress;

    /** Only failed logins use up attempts; call {@link #loginSucceeded} to give one back. */
    public void beforeLogin(String email, String address) {
        limiter.acquire(loginFrom(address), perAddress, WINDOW);
        limiter.acquire(loginTo(email, address), LOGINS_PER_ACCOUNT_AND_ADDRESS, WINDOW);
        limiter.acquire(loginTo(email), LOGINS_PER_ACCOUNT, WINDOW);
    }

    public void loginSucceeded(String email, String address) {
        limiter.release(loginFrom(address));
        limiter.release(loginTo(email));
        limiter.clear(loginTo(email, address));
    }

    /** Someone locked out by a forgotten password can log in as soon as they have reset it. */
    public void passwordReset(String email, String address) {
        limiter.clear(loginTo(email, address));
        limiter.clear(loginTo(email));
    }

    /** Registration, codes and password resets. */
    public void beforeAccountRequest(String address) {
        limiter.acquire("account|" + address, perAddress, WINDOW);
    }

    public boolean mayEmailResetLink(String email) {
        return limiter.tryAcquire("reset|" + normalize(email), RESET_EMAILS_PER_ACCOUNT, WINDOW);
    }

    private String loginFrom(String address) {
        return "login-address|" + address;
    }

    private String loginTo(String email) {
        return "login-account|" + normalize(email);
    }

    private String loginTo(String email, String address) {
        return "login|" + address + "|" + normalize(email);
    }

    private String normalize(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }
}
