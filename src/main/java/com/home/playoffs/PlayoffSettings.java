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
    public void setLastSyncMessage(String lastSyncMessage) { this.lastSyncMessage = lastSyncMessage; }
}
