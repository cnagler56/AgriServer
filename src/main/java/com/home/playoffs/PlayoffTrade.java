package com.home.playoffs;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

/** A completed trade: shares of a team changed hands at a price. */
@Entity
@Table(
    name = "playoff_trades",
    indexes = { @Index(name = "idx_playoff_trades_team", columnList = "teamId") }
)
public class PlayoffTrade {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long teamId;

    /** "S" for shares, or an option such as "C4000" / "P2000". See {@link Instrument}. */
    @Column(nullable = false, length = 8, columnDefinition = "varchar(8) not null default 'S'")
    private String instrument = Instrument.SHARES_CODE;

    @Column(nullable = false)
    private Long buyerId;

    @Column(nullable = false)
    private Long sellerId;

    @Column(nullable = false)
    private Long price;

    @Column(nullable = false)
    private Long quantity;

    private LocalDateTime createdAt;

    public Long getId() { return id; }

    public Long getTeamId() { return teamId; }
    public void setTeamId(Long teamId) { this.teamId = teamId; }

    public String getInstrument() { return instrument == null ? Instrument.SHARES_CODE : instrument; }
    public void setInstrument(String instrument) { this.instrument = instrument; }

    public Long getBuyerId() { return buyerId; }
    public void setBuyerId(Long buyerId) { this.buyerId = buyerId; }

    public Long getSellerId() { return sellerId; }
    public void setSellerId(Long sellerId) { this.sellerId = sellerId; }

    public long getPrice() { return price; }
    public void setPrice(Long price) { this.price = price; }

    public long getQuantity() { return quantity; }
    public void setQuantity(Long quantity) { this.quantity = quantity; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}
