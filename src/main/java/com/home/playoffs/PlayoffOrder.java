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
 * A limit order: a bid (BUY) or an offer (SELL) for some shares of a team at a
 * price. Selling more than you hold goes short.
 */
@Entity
@Table(
    name = "playoff_orders",
    indexes = {
        @Index(name = "idx_playoff_orders_team_status", columnList = "teamId,status"),
        @Index(name = "idx_playoff_orders_team_inst_status", columnList = "teamId,instrument,status"),
        @Index(name = "idx_playoff_orders_player_status", columnList = "playerId,status")
    }
)
public class PlayoffOrder {

    public enum Side { BUY, SELL }

    public enum Status { OPEN, FILLED, CANCELLED }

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

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 4)
    private Side side;

    @Column(nullable = false)
    private Long price;

    @Column(nullable = false)
    private Long quantity;

    /** Shares not yet traded. */
    @Column(nullable = false)
    private Long remaining;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    private Status status;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public Long getId() { return id; }

    public Long getPlayerId() { return playerId; }
    public void setPlayerId(Long playerId) { this.playerId = playerId; }

    public Long getTeamId() { return teamId; }
    public void setTeamId(Long teamId) { this.teamId = teamId; }

    public String getInstrument() { return instrument == null ? Instrument.SHARES_CODE : instrument; }
    public void setInstrument(String instrument) { this.instrument = instrument; }

    public Side getSide() { return side; }
    public void setSide(Side side) { this.side = side; }

    public long getPrice() { return price; }
    public void setPrice(Long price) { this.price = price; }

    public long getQuantity() { return quantity; }
    public void setQuantity(Long quantity) { this.quantity = quantity; }

    public long getRemaining() { return remaining; }
    public void setRemaining(Long remaining) { this.remaining = remaining; }

    public Status getStatus() { return status; }
    public void setStatus(Status status) { this.status = status; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }

    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
