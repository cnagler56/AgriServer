package com.home.playoffs;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import jakarta.annotation.PreDestroy;
import jakarta.transaction.Transactional;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import com.home.Service.EmailService;

/**
 * "Forgot password" for Team Exchange accounts. Same approach as the main
 * site's {@link com.home.Service.PasswordResetService}, against the game's own
 * players: a one-hour emailed link, stored only as a hash, used once. Resetting
 * signs the player out everywhere.
 */
@Service
public class PlayoffPasswordResetService {

    static final int LINK_MINUTES = 60;
    private static final int TOKEN_BYTES = 32;
    private static final int MIN_PASSWORD = 8;

    static final String BAD_LINK = "This reset link is invalid or has expired. Ask for a new one.";

    private final PlayoffUserRepository users;
    private final PlayoffSessionRepository sessions;
    private final PlayoffPasswordResetRepository resets;
    private final PasswordEncoder passwordEncoder;
    private final EmailService email;
    private final SecureRandom random = new SecureRandom();
    /**
     * Sends reset emails off the request thread, so the form answers at once
     * even when the mail provider is slow or down, and the response time doesn't
     * show whether the email belongs to an account.
     */
    private final ExecutorService mailer = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "playoffs-reset-mail");
        t.setDaemon(true);
        return t;
    });

    @Value("${app.frontend.url:http://localhost:3000}")
    private String frontendUrl;

    public PlayoffPasswordResetService(PlayoffUserRepository users, PlayoffSessionRepository sessions,
                                       PlayoffPasswordResetRepository resets, PasswordEncoder passwordEncoder,
                                       EmailService email) {
        this.users = users;
        this.sessions = sessions;
        this.resets = resets;
        this.passwordEncoder = passwordEncoder;
        this.email = email;
    }

    /**
     * Emails a reset link if there's a player with this address. Does nothing,
     * without saying so, if there isn't, so the form can't be used to find out
     * who has an account.
     */
    @Transactional
    public void requestReset(String rawEmail) {
        String address = rawEmail == null ? "" : rawEmail.trim().toLowerCase(Locale.ROOT);
        if (address.isEmpty() || PlayoffHouseService.HOUSE_EMAIL.equals(address)) return;
        PlayoffUser u = users.findByEmail(address).orElse(null);
        if (u == null) return;

        // Only the newest link works.
        resets.deleteByPlayerId(u.getId());

        String token = randomToken();
        PlayoffPasswordReset r = new PlayoffPasswordReset();
        r.setTokenHash(hash(token));
        r.setPlayerId(u.getId());
        LocalDateTime now = LocalDateTime.now();
        r.setCreatedAt(now);
        r.setExpiresAt(now.plusMinutes(LINK_MINUTES));
        resets.save(r);

        String link = frontendUrl + "/teamexchange/reset-password?token=" + token;
        String to = u.getEmail();
        String body = "Hi " + u.getDisplayName() + ",\n\n"
            + "Someone asked to reset the password for your Team Exchange account. "
            + "To choose a new one, open this link within " + LINK_MINUTES + " minutes:\n\n"
            + link + "\n\n"
            + "If you didn't ask for this, you can ignore this email. Your password won't change.\n";
        mailer.execute(() -> {
            try {
                email.send(to, "Reset your Team Exchange password", body);
            } catch (RuntimeException e) {
                System.err.println("[PLAYOFFS] reset email to " + to + " failed: " + e.getMessage());
            }
        });
    }

    @PreDestroy
    void stopMailer() {
        mailer.shutdown();
    }

    /** Sets a new password from a reset link, uses up the link and signs the player out everywhere. */
    @Transactional
    public void resetPassword(String token, String newPassword) {
        if (newPassword == null || newPassword.length() < MIN_PASSWORD)
            throw new PlayoffException(HttpStatus.BAD_REQUEST,
                "Password must be at least " + MIN_PASSWORD + " characters.");
        if (token == null || token.isBlank())
            throw new PlayoffException(HttpStatus.BAD_REQUEST, BAD_LINK);

        PlayoffPasswordReset r = resets.findByTokenHash(hash(token.trim()))
            .orElseThrow(() -> new PlayoffException(HttpStatus.BAD_REQUEST, BAD_LINK));
        // Expired links are left for the nightly cleanup.
        if (r.getExpiresAt() == null || r.getExpiresAt().isBefore(LocalDateTime.now()))
            throw new PlayoffException(HttpStatus.BAD_REQUEST, BAD_LINK);
        PlayoffUser u = users.findById(r.getPlayerId())
            .orElseThrow(() -> new PlayoffException(HttpStatus.BAD_REQUEST, BAD_LINK));

        u.setPasswordHash(passwordEncoder.encode(newPassword));
        users.save(u);
        resets.deleteByPlayerId(u.getId());
        sessions.deleteByPlayerId(u.getId());
    }

    @Scheduled(cron = "0 10 3 * * *", zone = "America/Chicago")
    @Transactional
    public void cleanupExpired() {
        int n = resets.deleteExpiredBefore(LocalDateTime.now());
        if (n > 0) System.out.println("[PLAYOFFS] cleaned up " + n + " expired password reset links");
    }

    private String randomToken() {
        byte[] bytes = new byte[TOKEN_BYTES];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String hash(String token) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(d);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
