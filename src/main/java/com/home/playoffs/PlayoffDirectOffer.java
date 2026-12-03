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
 * A bid or offer one player sends straight to another (they must share a
 * group). It never goes in the order book: only the player it was sent to can
 * take it, all at once, until it expires. The sender's points are held for it
 * like an open order while it's pending.
 */
@Entity
@Table(
    name = "playoff_direct_offers",
    indexes = {
        @Index(name = "idx_playoff_direct_from_status", columnList = "fromId,status"),
        @Index(name = "idx_playoff_direct_to_status", columnList = "toId,status"),
        @Index(name = "idx_playoff_direct_team_status", columnList = "teamId,status")
    }
)
public class PlayoffDirectOffer {

    /** CLOSED: the team paid out while it was pending. */
    public enum Status { PENDING, ACCEPTED, DECLINED, CANCELLED, CLOSED }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long fromId;

    @Column(nullable = false)
    private Long toId;

    @Column(nullable = false)
    private Long teamId;

    @Column(nullable = false, length = 8)
    private String instrument = Instrument.SHARES_CODE;

    /** The sender's side: BUY is a bid (the sender buys), SELL an offer (the sender sells). */
    // Plain varchar rather than a MySQL enum, so adding a value later needs no table change.
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 4, columnDefinition = "varchar(4) not null")
    private PlayoffOrder.Side side;

    @Column(nullable = false)
    private Long price;

    @Column(nullable = false)
    private Long quantity;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10, columnDefinition = "varchar(10) not null")
    private Status status;

    @Column(length = 140)
    private String note;

    private LocalDateTime createdAt;
    private LocalDateTime expiresAt;
    private LocalDateTime respondedAt;

    /** Pending and not yet past its expiry. */
    public boolean isLive(LocalDateTime now) {
        return status == Status.PENDING && expiresAt != null && expiresAt.isAfter(now);
    }

    public Long getId() { return id; }

    public Long getFromId() { return fromId; }
    public void setFromId(Long fromId) { this.fromId = fromId; }

    public Long getToId() { return toId; }
    public void setToId(Long toId) { this.toId = toId; }

    public Long getTeamId() { return teamId; }
    public void setTeamId(Long teamId) { this.teamId = teamId; }

    public String getInstrument() { return instrument == null ? Instrument.SHARES_CODE : instrument; }
    public void setInstrument(String instrument) { this.instrument = instrument; }

    public PlayoffOrder.Side getSide() { return side; }
    public void setSide(PlayoffOrder.Side side) { this.side = side; }

    public long getPrice() { return price; }
    public void setPrice(Long price) { this.price = price; }

    public long getQuantity() { return quantity; }
    public void setQuantity(Long quantity) { this.quantity = quantity; }

    public Status getStatus() { return status; }
    public void setStatus(Status status) { this.status = status; }

    public String getNote() { return note; }
    public void setNote(String note) { this.note = note; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }

    public LocalDateTime getExpiresAt() { return expiresAt; }
    public void setExpiresAt(LocalDateTime expiresAt) { this.expiresAt = expiresAt; }

    public LocalDateTime getRespondedAt() { return respondedAt; }
    public void setRespondedAt(LocalDateTime respondedAt) { this.respondedAt = respondedAt; }
}
