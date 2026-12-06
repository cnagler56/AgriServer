package com.home.playoffs;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Simple per-key limits (so many tries per window) to stop one person or a
 * script from running up server use: sign-ups and sign-ins per internet
 * address, trading actions per player. Kept in memory, which is fine for the
 * single AgriServer instance on Railway; a restart just resets the counts.
 */
@Component
public class PlayoffRateLimiter {

    /** One limit: at most {@code max} tries per {@code windowSeconds}. */
    public record Limit(String name, int max, long windowSeconds, String message) {}

    public static final Limit SIGN_UP = new Limit("signup", 10, 3600,
        "Too many new accounts from your connection. Try again later.");
    public static final Limit SIGN_IN_ADDRESS = new Limit("login-ip", 30, 900,
        "Too many sign-in attempts. Wait a few minutes and try again.");
    /** Wrong passwords per account (successful sign-ins don't count). */
    public static final Limit SIGN_IN_EMAIL = new Limit("login-email", 10, 900,
        "Too many sign-in attempts for that account. Wait a few minutes and try again.");
    /** "Forgot password" requests per internet address. */
    public static final Limit RESET_ADDRESS = new Limit("reset-ip", 10, 3600,
        "Too many password reset requests. Try again later.");
    /** Reset emails per account, so nobody can flood one person's inbox. */
    public static final Limit RESET_EMAIL = new Limit("reset-email", 3, 3600,
        "Too many password reset requests for that account. Check your email for the last link, or try again later.");
    /** Pages read by visitors who aren't signed in, per internet address. Generous: the market refreshes itself. */
    public static final Limit GUEST_READS = new Limit("guest-read", 240, 60,
        "Too many requests. Wait a moment and try again, or sign in.");
    /** Orders, quotes, cancels and direct bids and offers, per player. A two-sided quote counts once. */
    public static final Limit TRADING = new Limit("trade", 30, 60,
        "You're sending orders very fast. Wait a moment and try again.");

    private static final class Window {
        long start;
        int count;
    }

    private final Map<String, Window> windows = new ConcurrentHashMap<>();

    /** Count one try against the limit for this key, or refuse it with 429 Too Many Requests. */
    public void check(Limit limit, String key) {
        use(limit, key, true, true);
    }

    /** Refuse with 429 if the limit is already used up, without counting this try. */
    public void peek(Limit limit, String key) {
        use(limit, key, true, false);
    }

    /** Count one try (for example a failed one) without refusing it. */
    public void record(Limit limit, String key) {
        use(limit, key, false, true);
    }

    private void use(Limit limit, String key, boolean enforce, boolean count) {
        long now = System.currentTimeMillis();
        long span = limit.windowSeconds() * 1000;
        Window w = windows.computeIfAbsent(limit.name() + ":" + key, k -> new Window());
        synchronized (w) {
            if (now - w.start >= span) {
                w.start = now;
                w.count = 0;
            }
            if (enforce && w.count >= limit.max()) throw new PlayoffException(HttpStatus.TOO_MANY_REQUESTS, limit.message());
            if (count) w.count++;
        }
    }

    public void check(Limit limit, Long playerId) {
        check(limit, String.valueOf(playerId));
    }

    /**
     * The caller's internet address. Behind Railway's proxy the real address is
     * the last one the proxy added to X-Forwarded-For; earlier entries can be
     * made up by the caller, so they're ignored.
     */
    public static String clientAddress(HttpServletRequest req) {
        String fwd = req.getHeader("X-Forwarded-For");
        if (fwd != null && !fwd.isBlank()) {
            String[] parts = fwd.split(",");
            String last = parts[parts.length - 1].trim();
            if (!last.isEmpty()) return last;
        }
        return req.getRemoteAddr();
    }

    /** Forget windows that have ended, so the map doesn't grow forever. */
    @Scheduled(fixedDelay = 600_000)
    void cleanup() {
        long now = System.currentTimeMillis();
        windows.values().removeIf(w -> {
            synchronized (w) { return now - w.start > 3_600_000; }
        });
    }
}
