package com.home.playoffs;

import jakarta.servlet.http.HttpServletRequest;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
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
    private final PlayoffRateLimiter limits;
    private final PlayoffPasswordResetService resets;

    @Value("${APP_COOKIE_SAMESITE:Lax}")
    private String cookieSameSite;
    @Value("${APP_COOKIE_SECURE:false}")
    private boolean cookieSecure;

    public PlayoffAuthController(PlayoffAuthService auth, PlayoffRateLimiter limits,
                                 PlayoffPasswordResetService resets) {
        this.resets = resets;
        this.limits = limits;
        this.auth = auth;
    }

    /** What the browser sees about a player. Never includes the password hash. */
    /** showWelcome: the player hasn't closed the first-visit "how it works" popup yet. */
    public record PlayerView(Long id, String displayName, String email, boolean admin, boolean showWelcome) {}

    private PlayerView view(PlayoffUser u) {
        return new PlayerView(u.getId(), u.getDisplayName(), u.getEmail(), auth.isAdmin(u),
            u.getWelcomeSeenAt() == null);
    }

    public record RegisterRequest(String email, String displayName, String password) {}

    public record LoginRequest(String email, String password) {}

    /** Whether new accounts can be made right now, so the sign-up form can say so before anyone fills it in. */
    public record SignupStatus(boolean open, String message) {}

    @GetMapping("/signup-status")
    public SignupStatus signupStatus() {
        boolean open = auth.signupOpen();
        return new SignupStatus(open, open ? null : PlayoffAuthService.FULL_MESSAGE);
    }

    @PostMapping("/register")
    public ResponseEntity<PlayerView> register(@RequestBody RegisterRequest req, HttpServletRequest http) {
        limits.check(PlayoffRateLimiter.SIGN_UP, PlayoffRateLimiter.clientAddress(http));
        PlayoffUser u = auth.register(req.email(), req.displayName(), req.password());
        return withSession(u);
    }

    @PostMapping("/login")
    public ResponseEntity<PlayerView> login(@RequestBody LoginRequest req, HttpServletRequest http) {
        limits.check(PlayoffRateLimiter.SIGN_IN_ADDRESS, PlayoffRateLimiter.clientAddress(http));
        String account = req.email() == null ? "" : req.email().trim().toLowerCase();
        limits.peek(PlayoffRateLimiter.SIGN_IN_EMAIL, account);
        PlayoffUser u;
        try {
            u = auth.login(req.email(), req.password());
        } catch (PlayoffException e) {
            limits.record(PlayoffRateLimiter.SIGN_IN_EMAIL, account);
            throw e;
        }
        return withSession(u);
    }

    public record ForgotRequest(String email) {}

    public record ResetRequest(String token, String password) {}

    /** Always 204, whether or not the email has an account. */
    @PostMapping("/forgot-password")
    public ResponseEntity<Void> forgotPassword(@RequestBody ForgotRequest req, HttpServletRequest http) {
        limits.check(PlayoffRateLimiter.RESET_ADDRESS, PlayoffRateLimiter.clientAddress(http));
        String account = req.email() == null ? "" : req.email().trim().toLowerCase();
        limits.check(PlayoffRateLimiter.RESET_EMAIL, account);
        resets.requestReset(req.email());
        return ResponseEntity.noContent().build();
    }

    /** Sets the new password. The player signs in again afterwards (all their sessions are ended). */
    @PostMapping("/reset-password")
    public ResponseEntity<Void> resetPassword(@RequestBody ResetRequest req, HttpServletRequest http) {
        limits.check(PlayoffRateLimiter.RESET_ADDRESS, PlayoffRateLimiter.clientAddress(http));
        resets.resetPassword(req.token(), req.password());
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/me")
    public ResponseEntity<PlayerView> me(@CookieValue(name = COOKIE_NAME, required = false) String token) {
        return auth.findPlayerByToken(token)
            .map(u -> ResponseEntity.ok(view(u)))
            .orElseGet(() -> ResponseEntity.status(401).build());
    }

    @PostMapping("/welcome-seen")
    public ResponseEntity<Void> welcomeSeen(@CookieValue(name = COOKIE_NAME, required = false) String token) {
        auth.markWelcomeSeen(auth.requirePlayer(token));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(@CookieValue(name = COOKIE_NAME, required = false) String token) {
        auth.invalidate(token);
        return ResponseEntity.noContent()
            .header(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO).toString())
            .build();
    }

    private ResponseEntity<PlayerView> withSession(PlayoffUser u) {
        String token = auth.createSession(u.getId());
        return ResponseEntity.ok()
            .header(HttpHeaders.SET_COOKIE,
                cookie(token, Duration.ofDays(PlayoffAuthService.SESSION_LIFETIME_DAYS)).toString())
            .body(view(u));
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
