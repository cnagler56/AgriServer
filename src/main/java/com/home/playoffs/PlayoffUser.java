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
 * A player in the NFL Playoffs game. Deliberately separate from the Just4Ag
 * {@code users} table: a Just4Ag account cannot sign in here and vice versa,
 * and this section can be lifted into its own app later without untangling
 * shared rows.
 *
 * Never serialized directly; the controller maps it to {@link PlayoffAuthController.PlayerView}
 * so the password hash can't leak.
 */
@Entity
@Table(
    name = "playoff_users",
    indexes = { @Index(name = "idx_playoff_users_email", columnList = "email", unique = true) }
)
public class PlayoffUser {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Stored lower-cased and trimmed so sign-in is case-insensitive. */
    @Column(nullable = false, length = 255)
    private String email;

    /** Name other players see (leaderboards, trades). */
    @Column(nullable = false, length = 40)
    private String displayName;

    /** BCrypt hash. The raw password is never stored. */
    @Column(nullable = false, length = 100)
    private String passwordHash;

    private LocalDateTime createdAt;

    /** The group whose leaderboard opens first. Null: everyone. */
    private Long defaultGroupId;

    /** When the player closed the first-visit "how it works" popup; null until then. */
    private LocalDateTime welcomeSeenAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getEmail() { return email; }
    public void setEmail(String email) { this.email = email; }

    public String getDisplayName() { return displayName; }
    public void setDisplayName(String displayName) { this.displayName = displayName; }

    public String getPasswordHash() { return passwordHash; }
    public void setPasswordHash(String passwordHash) { this.passwordHash = passwordHash; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }

    public LocalDateTime getWelcomeSeenAt() { return welcomeSeenAt; }
    public void setWelcomeSeenAt(LocalDateTime welcomeSeenAt) { this.welcomeSeenAt = welcomeSeenAt; }

    public Long getDefaultGroupId() { return defaultGroupId; }
    public void setDefaultGroupId(Long defaultGroupId) { this.defaultGroupId = defaultGroupId; }
}
