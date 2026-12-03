package com.home.playoffs;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

/**
 * A group owner asked a player to join. The player becomes a member only once
 * they accept. Joining with a group's code skips this: that player chose to join.
 */
@Entity
@Table(
    name = "playoff_group_invites",
    indexes = {
        @Index(name = "idx_playoff_group_invites_player_status", columnList = "playerId,status"),
        @Index(name = "idx_playoff_group_invites_group_status", columnList = "groupId,status")
    }
)
public class PlayoffGroupInvite {

    public enum Status { PENDING, ACCEPTED, DECLINED, CANCELLED }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long groupId;

    /** The player invited. */
    @Column(nullable = false)
    private Long playerId;

    @Column(nullable = false)
    private Long invitedBy;

    // Plain varchar rather than a MySQL enum, so adding a value later needs no table change.
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10, columnDefinition = "varchar(10) not null")
    private Status status;

    private LocalDateTime createdAt;
    private LocalDateTime respondedAt;

    public Long getId() { return id; }

    public Long getGroupId() { return groupId; }
    public void setGroupId(Long groupId) { this.groupId = groupId; }

    public Long getPlayerId() { return playerId; }
    public void setPlayerId(Long playerId) { this.playerId = playerId; }

    public Long getInvitedBy() { return invitedBy; }
    public void setInvitedBy(Long invitedBy) { this.invitedBy = invitedBy; }

    public Status getStatus() { return status; }
    public void setStatus(Status status) { this.status = status; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }

    public LocalDateTime getRespondedAt() { return respondedAt; }
    public void setRespondedAt(LocalDateTime respondedAt) { this.respondedAt = respondedAt; }
}
