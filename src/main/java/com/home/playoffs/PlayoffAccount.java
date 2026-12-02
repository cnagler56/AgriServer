package com.home.playoffs;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * A player's points balance. Created the first time a player touches the
 * market, funded with the starting points in effect at that moment.
 *
 * Cash includes the proceeds of short sales; the points that must stay free to
 * cover shorts and open orders are worked out by {@link PlayoffMarketService}.
 */
@Entity
@Table(name = "playoff_accounts")
public class PlayoffAccount {

    /** Same as {@link PlayoffUser#getId()}. */
    @Id
    private Long playerId;

    private Long cash;

    public Long getPlayerId() { return playerId; }
    public void setPlayerId(Long playerId) { this.playerId = playerId; }

    public long getCash() { return cash == null ? 0 : cash; }
    public void setCash(Long cash) { this.cash = cash; }
}
