package com.home.playoffs;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

/**
 * Server-side sign-in session for the NFL Playoffs section. Same idea as
 * {@link com.home.Domain.UserSession} but in its own table and keyed to
 * {@link PlayoffUser}, so the two logins never resolve each other's cookies.
 */
@Entity
@Table(
    name = "playoff_sessions",
    indexes = { @Index(name = "idx_playoff_sessions_token", columnList = "token", unique = true) }
)
public class PlayoffSession {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Opaque random token carried in the HttpOnly cookie. Treat like a password. */
    @Column(nullable = false, length = 64)
    private String token;

    @Column(nullable = false)
    private Long playerId;

    private LocalDateTime createdAt;

    private LocalDateTime expiresAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getToken() { return token; }
    public void setToken(String token) { this.token = token; }

    public Long getPlayerId() { return playerId; }
    public void setPlayerId(Long playerId) { this.playerId = playerId; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }

    public LocalDateTime getExpiresAt() { return expiresAt; }
    public void setExpiresAt(LocalDateTime expiresAt) { this.expiresAt = expiresAt; }
}
