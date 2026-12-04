package com.home.playoffs;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import jakarta.transaction.Transactional;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * Sign-up, sign-in and sessions for the NFL Playoffs section. Mirrors the
 * main site's {@link com.home.Service.SessionService} approach (opaque token
 * in an HttpOnly cookie, row lookup per request) but against its own tables.
 * Sign-up is open: anyone who reaches the page can create a player.
 */
@Service
public class PlayoffAuthService {

    static final int SESSION_LIFETIME_DAYS = 30;
    private static final int TOKEN_BYTES = 32;
    private static final int MIN_PASSWORD = 8;
    private static final int MAX_DISPLAY_NAME = 40;

    private final PlayoffUserRepository users;
    private final PlayoffSessionRepository sessions;
    private final PasswordEncoder passwordEncoder;
    private final PlayoffSettingsService settings;
    private final SecureRandom random = new SecureRandom();
    private final Set<String> adminEmails;

    /**
     * @param adminEmails comma-separated player emails that get the commissioner
     *        (admin) pages, from the PLAYOFFS_ADMIN_EMAILS environment variable.
     */
    public PlayoffAuthService(PlayoffUserRepository users, PlayoffSessionRepository sessions,
                              PasswordEncoder passwordEncoder, PlayoffSettingsService settings,
                              @Value("${PLAYOFFS_ADMIN_EMAILS:}") String adminEmails) {
        this.settings = settings;
        this.users = users;
        this.sessions = sessions;
        this.passwordEncoder = passwordEncoder;
        this.adminEmails = Arrays.stream(adminEmails.split(","))
            .map(PlayoffAuthService::normalizeEmail)
            .filter(s -> !s.isEmpty())
            .collect(Collectors.toUnmodifiableSet());
    }

    public boolean isAdmin(PlayoffUser u) {
        return u != null && adminEmails.contains(u.getEmail());
    }

    /** The signed-in player for this cookie, or 401. */
    public PlayoffUser requirePlayer(String token) {
        return findPlayerByToken(token)
            .orElseThrow(() -> new PlayoffException(HttpStatus.UNAUTHORIZED, "Please sign in."));
    }

    /** The signed-in player if they're a commissioner, otherwise 401 / 403. */
    public PlayoffUser requireAdmin(String token) {
        PlayoffUser u = requirePlayer(token);
        if (!isAdmin(u)) throw new PlayoffException(HttpStatus.FORBIDDEN, "Commissioner access only.");
        return u;
    }

    /** Player accounts, not counting the House. */
    public long playerCount() {
        long n = users.count();
        return users.findByEmail(PlayoffHouseService.HOUSE_EMAIL).isPresent() ? n - 1 : n;
    }

    /** Whether there's room for another player under the commissioner's limit. */
    public boolean signupOpen() {
        return playerCount() < settings.get().getMaxPlayers();
    }

    static final String FULL_MESSAGE = "Team Exchange is full right now, so new accounts are closed. Check back later.";

    /** Synchronized so two sign-ups at once can't both take the last place. */
    public synchronized PlayoffUser register(String email, String displayName, String password) {
        String cleanEmail = normalizeEmail(email);
        String cleanName = displayName == null ? "" : displayName.trim();

        if (cleanEmail.isEmpty() || !cleanEmail.contains("@"))
            throw new PlayoffException(HttpStatus.BAD_REQUEST, "Enter a valid email address.");
        if (cleanName.length() < 2 || cleanName.length() > MAX_DISPLAY_NAME)
            throw new PlayoffException(HttpStatus.BAD_REQUEST,
                "Display name must be 2 to " + MAX_DISPLAY_NAME + " characters.");
        if (password == null || password.length() < MIN_PASSWORD)
            throw new PlayoffException(HttpStatus.BAD_REQUEST,
                "Password must be at least " + MIN_PASSWORD + " characters.");
        if (users.findByEmail(cleanEmail).isPresent())
            throw new PlayoffException(HttpStatus.CONFLICT, "An account with that email already exists.");
        if (users.existsByDisplayNameIgnoreCase(cleanName)
                || PlayoffHouseService.HOUSE_NAME.equalsIgnoreCase(cleanName))
            throw new PlayoffException(HttpStatus.CONFLICT, "That display name is taken.");
        // The House's account is created by the server, never through sign-up.
        if (PlayoffHouseService.HOUSE_EMAIL.equals(cleanEmail))
            throw new PlayoffException(HttpStatus.CONFLICT, "An account with that email already exists.");
        // The commissioner can always sign up, so a full game can't lock them out.
        if (!signupOpen() && !adminEmails.contains(cleanEmail))
            throw new PlayoffException(HttpStatus.FORBIDDEN, FULL_MESSAGE);

        PlayoffUser u = new PlayoffUser();
        u.setEmail(cleanEmail);
        u.setDisplayName(cleanName);
        u.setPasswordHash(passwordEncoder.encode(password));
        u.setCreatedAt(LocalDateTime.now());
        return users.save(u);
    }

    /** One message for both unknown email and wrong password, so sign-in doesn't reveal who has an account. */
    public PlayoffUser login(String email, String password) {
        return users.findByEmail(normalizeEmail(email))
            .filter(u -> password != null && passwordEncoder.matches(password, u.getPasswordHash()))
            .orElseThrow(() -> new PlayoffException(HttpStatus.UNAUTHORIZED, "Invalid email or password."));
    }

    /** Records that the player has closed the first-visit welcome popup, so it doesn't show again. */
    public void markWelcomeSeen(PlayoffUser u) {
        if (u.getWelcomeSeenAt() != null) return;
        u.setWelcomeSeenAt(LocalDateTime.now());
        users.save(u);
    }

    public String createSession(Long playerId) {
        PlayoffSession s = new PlayoffSession();
        s.setToken(randomToken());
        s.setPlayerId(playerId);
        LocalDateTime now = LocalDateTime.now();
        s.setCreatedAt(now);
        s.setExpiresAt(now.plusDays(SESSION_LIFETIME_DAYS));
        sessions.save(s);
        return s.getToken();
    }

    public Optional<PlayoffUser> findPlayerByToken(String token) {
        if (token == null || token.isBlank()) return Optional.empty();
        Optional<PlayoffSession> found = sessions.findByToken(token);
        if (found.isEmpty()) return Optional.empty();
        PlayoffSession s = found.get();
        if (s.getExpiresAt() != null && s.getExpiresAt().isBefore(LocalDateTime.now())) {
            sessions.delete(s);
            return Optional.empty();
        }
        return users.findById(s.getPlayerId());
    }

    @Transactional
    public void invalidate(String token) {
        if (token == null || token.isBlank()) return;
        sessions.deleteByToken(token);
    }

    @Scheduled(cron = "0 5 3 * * *", zone = "America/Chicago")
    @Transactional
    public void cleanupExpired() {
        int n = sessions.deleteExpiredBefore(LocalDateTime.now());
        if (n > 0) System.out.println("[PLAYOFFS] cleaned up " + n + " expired sessions");
    }

    private static String normalizeEmail(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }

    private String randomToken() {
        byte[] bytes = new byte[TOKEN_BYTES];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
