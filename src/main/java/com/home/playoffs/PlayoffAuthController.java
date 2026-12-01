package com.home.playoffs;

import java.time.Duration;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Auth endpoints for the NFL Playoffs section, all under /playoffs/auth.
 *
 * The session cookie ({@link #COOKIE_NAME}) is scoped to Path=/playoffs, so the
 * browser only sends it to playoffs endpoints and it never mixes with the main
 * site's agri_session cookie. SameSite/Secure follow the same env vars as the
 * main site (APP_COOKIE_SAMESITE, APP_COOKIE_SECURE).
 */
@RestController
@RequestMapping("/playoffs/auth")
public class PlayoffAuthController {

    public static final String COOKIE_NAME = "nfl_session";
    private static final String COOKIE_PATH = "/playoffs";

    private final PlayoffAuthService auth;

    @Value("${APP_COOKIE_SAMESITE:Lax}")
    private String cookieSameSite;
    @Value("${APP_COOKIE_SECURE:false}")
    private boolean cookieSecure;

    public PlayoffAuthController(PlayoffAuthService auth) {
        this.auth = auth;
    }

    /** What the browser sees about a player. Never includes the password hash. */
    public record PlayerView(Long id, String displayName, String email) {
        static PlayerView of(PlayoffUser u) {
            return new PlayerView(u.getId(), u.getDisplayName(), u.getEmail());
        }
    }

    public record RegisterRequest(String email, String displayName, String password) {}

    public record LoginRequest(String email, String password) {}

    @PostMapping("/register")
    public ResponseEntity<PlayerView> register(@RequestBody RegisterRequest req) {
        PlayoffUser u = auth.register(req.email(), req.displayName(), req.password());
        return withSession(u);
    }

    @PostMapping("/login")
    public ResponseEntity<PlayerView> login(@RequestBody LoginRequest req) {
        PlayoffUser u = auth.login(req.email(), req.password());
        return withSession(u);
    }

    @GetMapping("/me")
    public ResponseEntity<PlayerView> me(@CookieValue(name = COOKIE_NAME, required = false) String token) {
        return auth.findPlayerByToken(token)
            .map(u -> ResponseEntity.ok(PlayerView.of(u)))
            .orElseGet(() -> ResponseEntity.status(401).build());
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(@CookieValue(name = COOKIE_NAME, required = false) String token) {
        auth.invalidate(token);
        return ResponseEntity.noContent()
            .header(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO).toString())
            .build();
    }

    /** Spring Boot hides exception messages by default, so return ours explicitly. */
    @ExceptionHandler(PlayoffAuthException.class)
    public ResponseEntity<Map<String, String>> onAuthError(PlayoffAuthException e) {
        return ResponseEntity.status(e.getStatus()).body(Map.of("message", e.getMessage()));
    }

    private ResponseEntity<PlayerView> withSession(PlayoffUser u) {
        String token = auth.createSession(u.getId());
        return ResponseEntity.ok()
            .header(HttpHeaders.SET_COOKIE,
                cookie(token, Duration.ofDays(PlayoffAuthService.SESSION_LIFETIME_DAYS)).toString())
            .body(PlayerView.of(u));
    }

    private ResponseCookie cookie(String value, Duration maxAge) {
        return ResponseCookie.from(COOKIE_NAME, value)
            .httpOnly(true)
            .secure(cookieSecure)
            .sameSite(cookieSameSite)
            .path(COOKIE_PATH)
            .maxAge(maxAge)
            .build();
    }
}
