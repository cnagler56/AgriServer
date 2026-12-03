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
 * Record of a position being paid out when its team settled. Amount is
 * quantity x value, so it is negative for a short position.
 */
@Entity
@Table(
    name = "playoff_settlements",
    indexes = { @Index(name = "idx_playoff_settlements_player", columnList = "playerId") }
)
public class PlayoffSettlement {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long playerId;

    @Column(nullable = false)
    private Long teamId;

    /** "S" for shares, or an option such as "C4000" / "P2000". See {@link Instrument}. */
    @Column(nullable = false, length = 8, columnDefinition = "varchar(8) not null default 'S'")
    private String instrument = Instrument.SHARES_CODE;

    @Column(nullable = false)
    private Long quantity;

    @Column(nullable = false)
    private Long valuePerShare;

    @Column(nullable = false)
    private Long amount;

    private LocalDateTime createdAt;

    public Long getId() { return id; }

    public Long getPlayerId() { return playerId; }
    public void setPlayerId(Long playerId) { this.playerId = playerId; }

    public Long getTeamId() { return teamId; }
    public void setTeamId(Long teamId) { this.teamId = teamId; }

    public String getInstrument() { return instrument == null ? Instrument.SHARES_CODE : instrument; }
    public void setInstrument(String instrument) { this.instrument = instrument; }

    public long getQuantity() { return quantity; }
    public void setQuantity(Long quantity) { this.quantity = quantity; }

    public long getValuePerShare() { return valuePerShare; }
    public void setValuePerShare(Long valuePerShare) { this.valuePerShare = valuePerShare; }

    public long getAmount() { return amount; }
    public void setAmount(Long amount) { this.amount = amount; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}
