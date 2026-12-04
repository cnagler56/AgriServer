package com.home.playoffs;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * Game-wide settings, stored as a single row (id 1). Every field is a nullable
 * wrapper; {@link PlayoffSettingsService} fills in defaults, so columns can be
 * added later without breaking the existing row.
 */
@Entity
@Table(name = "playoff_settings")
public class PlayoffSettings {

    @Id
    private Long id;

    /** Points a player starts with. Only affects accounts created after a change. */
    private Long startingPoints;

    /** Points one share earns at each level. A champion earns all five. */
    private Long payoutPlayoffs;
    private Long payoutWildCard;
    private Long payoutDivisional;
    private Long payoutConference;
    private Long payoutSuperBowl;

    /** Whether a top seed's first-round bye earns the Wild Card points. */
    private Boolean byeCountsAsWin;

    private Boolean tradingOpen;

    /** NFL season year, e.g. 2026 for the season whose Super Bowl is in Feb 2027. */
    private Integer season;

    /** True once the 14 playoff teams are known; non-playoff teams then settle at 0. */
    private Boolean fieldSet;

    private LocalDateTime lastSyncAt;

    @Column(length = 500)
    private String lastSyncMessage;

    // ── The House: an automatic market maker (see PlayoffHouseService) ──
    private Boolean houseEnabled;
    /** Full width of the House's quotes around expected value, in percent (8 = bid 4% under, offer 4% over). */
    private Long houseSpreadPercent;
    /** Each quote is for a random number of shares in this range. */
    private Long houseMinShares;
    private Long houseMaxShares;
    /** The most shares of one team the House will hold, long or short. */
    private Long houseMaxPosition;
    /** Points the House's account starts with. */
    private Long houseBankroll;

    /** Most player accounts allowed (the House doesn't count). Sign-up closes once reached; existing players are unaffected. */
    private Long maxPlayers;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public Long getStartingPoints() { return startingPoints; }
    public void setStartingPoints(Long startingPoints) { this.startingPoints = startingPoints; }

    public Long getPayoutPlayoffs() { return payoutPlayoffs; }
    public void setPayoutPlayoffs(Long v) { this.payoutPlayoffs = v; }

    public Long getPayoutWildCard() { return payoutWildCard; }
    public void setPayoutWildCard(Long v) { this.payoutWildCard = v; }

    public Long getPayoutDivisional() { return payoutDivisional; }
    public void setPayoutDivisional(Long v) { this.payoutDivisional = v; }

    public Long getPayoutConference() { return payoutConference; }
    public void setPayoutConference(Long v) { this.payoutConference = v; }

    public Long getPayoutSuperBowl() { return payoutSuperBowl; }
    public void setPayoutSuperBowl(Long v) { this.payoutSuperBowl = v; }

    public Boolean getByeCountsAsWin() { return byeCountsAsWin; }
    public void setByeCountsAsWin(Boolean v) { this.byeCountsAsWin = v; }

    public Boolean getTradingOpen() { return tradingOpen; }
    public void setTradingOpen(Boolean v) { this.tradingOpen = v; }

    public Integer getSeason() { return season; }
    public void setSeason(Integer season) { this.season = season; }

    public Boolean getFieldSet() { return fieldSet; }
    public void setFieldSet(Boolean fieldSet) { this.fieldSet = fieldSet; }

    public LocalDateTime getLastSyncAt() { return lastSyncAt; }
    public void setLastSyncAt(LocalDateTime lastSyncAt) { this.lastSyncAt = lastSyncAt; }

    public String getLastSyncMessage() { return lastSyncMessage; }

    public Boolean getHouseEnabled() { return houseEnabled; }
    public void setHouseEnabled(Boolean v) { this.houseEnabled = v; }

    public Long getHouseSpreadPercent() { return houseSpreadPercent; }
    public void setHouseSpreadPercent(Long v) { this.houseSpreadPercent = v; }

    public Long getHouseMinShares() { return houseMinShares; }
    public void setHouseMinShares(Long v) { this.houseMinShares = v; }

    public Long getHouseMaxShares() { return houseMaxShares; }
    public void setHouseMaxShares(Long v) { this.houseMaxShares = v; }

    public Long getHouseMaxPosition() { return houseMaxPosition; }
    public void setHouseMaxPosition(Long v) { this.houseMaxPosition = v; }

    public Long getHouseBankroll() { return houseBankroll; }
    public void setHouseBankroll(Long v) { this.houseBankroll = v; }

    public Long getMaxPlayers() { return maxPlayers; }
    public void setMaxPlayers(Long v) { this.maxPlayers = v; }
    public void setLastSyncMessage(String lastSyncMessage) { this.lastSyncMessage = lastSyncMessage; }
}
