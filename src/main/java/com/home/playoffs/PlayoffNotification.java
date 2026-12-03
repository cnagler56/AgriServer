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

/** One message in a player's notifications list. readAt is null until they've seen it. */
@Entity
@Table(
    name = "playoff_notifications",
    indexes = { @Index(name = "idx_playoff_notifications_player", columnList = "playerId,id") }
)
public class PlayoffNotification {

    /** What a notification is about; players choose which of these they get, and how. */
    public enum Event { TRADE, PAYOUT, RESULT, PRICE, DIRECT, GROUP, TEST }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long playerId;

    // Plain varchar rather than a MySQL enum, so adding an event needs no table
    // change (PlayoffSchemaFixes converts tables made before this).
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10, columnDefinition = "varchar(10) not null")
    private Event event;

    @Column(nullable = false, length = 120)
    private String title;

    @Column(nullable = false, length = 500)
    private String body;

    /** Page to open, e.g. /teamexchange/team?id=12. */
    @Column(length = 200)
    private String link;

    private LocalDateTime createdAt;
    private LocalDateTime readAt;

    public Long getId() { return id; }

    public Long getPlayerId() { return playerId; }
    public void setPlayerId(Long playerId) { this.playerId = playerId; }

    public Event getEvent() { return event; }
    public void setEvent(Event event) { this.event = event; }

    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }

    public String getBody() { return body; }
    public void setBody(String body) { this.body = body; }

    public String getLink() { return link; }
    public void setLink(String link) { this.link = link; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }

    public LocalDateTime getReadAt() { return readAt; }
    public void setReadAt(LocalDateTime readAt) { this.readAt = readAt; }
}
