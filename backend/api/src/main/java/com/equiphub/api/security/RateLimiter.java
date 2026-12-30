package com.equiphub.api.security;

import com.equiphub.api.exception.TooManyRequestsException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Counts attempts per key in fixed time windows. The counts live in memory:
 * each server keeps its own, and a restart clears them.
 */
@Component
public class RateLimiter {

    private record Window(Instant endsAt, int attempts) {
        boolean isOver() {
            return !Instant.now().isBefore(endsAt);
        }
    }

    private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();

    /**
     * Counts one attempt. Call it before doing the work, so that simultaneous
     * attempts cannot all slip in under the limit.
     *
     * @throws TooManyRequestsException if the key has used up its attempts
     */
    public void acquire(String key, int limit, Duration length) {
        Window window = count(key, length);
        if (window.attempts() > limit) {
            throw new TooManyRequestsException(Duration.between(Instant.now(), window.endsAt()));
        }
    }

    /** Like {@link #acquire}, for callers that must not reveal that the limit was reached. */
    public boolean tryAcquire(String key, int limit, Duration length) {
        return count(key, length).attempts() <= limit;
    }

    private Window count(String key, Duration length) {
        return windows.compute(key, (k, current) -> current == null || current.isOver()
                ? new Window(Instant.now().plus(length), 1)
                : new Window(current.endsAt(), current.attempts() + 1));
    }

    /** Takes back one attempt that turned out to be legitimate. */
    public void release(String key) {
        windows.computeIfPresent(key, (k, current) -> new Window(current.endsAt(), current.attempts() - 1));
    }

    public void clear(String key) {
        windows.remove(key);
    }

    @Scheduled(fixedDelay = 600_000)
    void forgetFinishedWindows() {
        windows.values().removeIf(Window::isOver);
    }
}
