package com.home.playoffs;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

/** The share price a player was last told about for a team, so price alerts fire on moves from there. */
@Entity
@Table(
    name = "playoff_price_marks",
    indexes = { @Index(name = "idx_playoff_price_marks_player_team", columnList = "playerId,teamId", unique = true) }
)
public class PlayoffPriceMark {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long playerId;

    @Column(nullable = false)
    private Long teamId;

    @Column(nullable = false)
    private Long price;

    public Long getId() { return id; }
    public Long getPlayerId() { return playerId; }
    public void setPlayerId(Long playerId) { this.playerId = playerId; }
    public Long getTeamId() { return teamId; }
    public void setTeamId(Long teamId) { this.teamId = teamId; }
    public long getPrice() { return price; }
    public void setPrice(Long price) { this.price = price; }
}
