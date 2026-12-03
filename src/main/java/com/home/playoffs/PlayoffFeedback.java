package com.home.playoffs;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

/** A suggestion a player sent from the Feedback tab. Only commissioners can read these. */
@Entity
@Table(
    name = "playoff_feedback",
    indexes = { @Index(name = "idx_playoff_feedback_player", columnList = "playerId") }
)
public class PlayoffFeedback {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long playerId;

    @Column(nullable = false, length = 2000)
    private String message;

    private LocalDateTime createdAt;

    /** Set once a commissioner marks it handled. */
    private Boolean handled;

    public Long getId() { return id; }

    public Long getPlayerId() { return playerId; }
    public void setPlayerId(Long playerId) { this.playerId = playerId; }

    public String getMessage() { return message; }
    public void setMessage(String message) { this.message = message; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }

    public boolean isHandled() { return Boolean.TRUE.equals(handled); }
    public void setHandled(Boolean handled) { this.handled = handled; }
}
