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
 * A group of players with its own leaderboard, e.g. a set of friends. The owner
 * adds or removes members; anyone with the join code can join. Groups only
 * change who is ranked together: points and trading are the same for everyone.
 */
@Entity
@Table(
    name = "playoff_groups",
    indexes = { @Index(name = "idx_playoff_groups_code", columnList = "joinCode", unique = true) }
)
public class PlayoffGroup {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 40)
    private String name;

    @Column(nullable = false)
    private Long ownerId;

    /** Short code friends type in to join, e.g. "K7QM2P". */
    @Column(nullable = false, length = 8)
    private String joinCode;

    private LocalDateTime createdAt;

    public Long getId() { return id; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public Long getOwnerId() { return ownerId; }
    public void setOwnerId(Long ownerId) { this.ownerId = ownerId; }

    public String getJoinCode() { return joinCode; }
    public void setJoinCode(String joinCode) { this.joinCode = joinCode; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}
