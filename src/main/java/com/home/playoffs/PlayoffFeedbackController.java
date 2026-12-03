package com.home.playoffs;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Feedback: any player can send a suggestion; only commissioners (emails in
 * PLAYOFFS_ADMIN_EMAILS) can read, mark handled or delete them. Players never
 * see anyone's feedback, including their own after sending.
 */
@RestController
@RequestMapping("/playoffs")
public class PlayoffFeedbackController {

    private static final int MAX_LENGTH = 2000;
    /** Enough for real use; stops someone flooding the inbox. */
    private static final int MAX_PER_DAY = 20;

    private final PlayoffAuthService auth;
    private final PlayoffFeedbackRepository feedback;
    private final PlayoffUserRepository users;

    public PlayoffFeedbackController(PlayoffAuthService auth, PlayoffFeedbackRepository feedback,
                                     PlayoffUserRepository users) {
        this.auth = auth;
        this.feedback = feedback;
        this.users = users;
    }

    public record SendRequest(String message) {}

    public record FeedbackView(long id, String playerName, String playerEmail, String message, Instant sentAt,
                               boolean handled) {}

    public record HandledRequest(Boolean handled) {}

    @PostMapping("/feedback")
    public ResponseEntity<Map<String, String>> send(
            @CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
            @RequestBody SendRequest req) {
        PlayoffUser p = auth.requirePlayer(token);
        String text = req.message() == null ? "" : req.message().trim();
        if (text.isEmpty()) throw PlayoffException.badRequest("Write something first.");
        if (text.length() > MAX_LENGTH)
            throw PlayoffException.badRequest("Please keep it under " + MAX_LENGTH + " characters.");
        if (feedback.countByPlayerIdAndCreatedAtAfter(p.getId(), LocalDateTime.now().minusDays(1)) >= MAX_PER_DAY)
            throw PlayoffException.badRequest("You've sent a lot of feedback today. Please try again tomorrow.");
        PlayoffFeedback f = new PlayoffFeedback();
        f.setPlayerId(p.getId());
        f.setMessage(text);
        f.setCreatedAt(LocalDateTime.now());
        f.setHandled(false);
        feedback.save(f);
        return ResponseEntity.ok(Map.of("message", "Thanks! Your feedback was sent."));
    }

    /** Commissioner inbox, newest first. */
    @GetMapping("/admin/feedback")
    public List<FeedbackView> inbox(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token) {
        auth.requireAdmin(token);
        List<PlayoffFeedback> all = feedback.findAllByOrderByIdDesc();
        Map<Long, PlayoffUser> byId = new HashMap<>();
        users.findAllById(all.stream().map(PlayoffFeedback::getPlayerId).collect(Collectors.toSet()))
            .forEach(u -> byId.put(u.getId(), u));
        return all.stream().map(f -> {
            PlayoffUser u = byId.get(f.getPlayerId());
            return new FeedbackView(f.getId(), u == null ? "(deleted player)" : u.getDisplayName(),
                u == null ? "" : u.getEmail(), f.getMessage(),
                f.getCreatedAt() == null ? null : f.getCreatedAt().atZone(ZoneId.systemDefault()).toInstant(),
                f.isHandled());
        }).toList();
    }

    @PutMapping("/admin/feedback/{id}")
    public ResponseEntity<Void> setHandled(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                                           @PathVariable Long id, @RequestBody HandledRequest req) {
        auth.requireAdmin(token);
        PlayoffFeedback f = feedback.findById(id).orElseThrow(() -> PlayoffException.notFound("No such feedback."));
        f.setHandled(Boolean.TRUE.equals(req.handled()));
        feedback.save(f);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/admin/feedback/{id}")
    public ResponseEntity<Void> delete(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                                       @PathVariable Long id) {
        auth.requireAdmin(token);
        feedback.deleteById(id);
        return ResponseEntity.noContent().build();
    }
}
