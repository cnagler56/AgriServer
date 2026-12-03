package com.home.playoffs;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * One team and how far it has got. The id is ESPN's team id (the numbering our
 * data sources share), so syncs can upsert by id. Milestone flags are nullable wrappers (null = not yet)
 * so new columns can be added later without breaking existing rows.
 *
 * Once a team's final value is known (knocked out, missed the playoffs, or won
 * the Super Bowl) it is settled: every position is paid {@link #settledValue}
 * per share and the team's market closes.
 */
@Entity
@Table(name = "nfl_teams")
public class NflTeam {

    @Id
    private Long id;

    /** "NFL" or "CFB" (see {@link League}). Null on rows from before college was added, which are NFL. */
    @Column(length = 3)
    private String league;

    @Column(nullable = false, length = 5)
    private String abbreviation;

    @Column(length = 60)
    private String displayName;

    @Column(length = 30)
    private String shortName;

    /** "AFC" or "NFC". */
    @Column(length = 3)
    private String conference;

    private Integer wins;
    private Integer losses;
    private Integer ties;

    /** Current playoff seed (projected until the field is set; 1-7 are in), or null. */
    private Integer playoffSeed;

    private Boolean madePlayoffs;
    private Boolean wonWildCard;
    private Boolean wonDivisional;
    private Boolean wonConference;
    private Boolean wonSuperBowl;
    private Boolean eliminated;

    /** Points paid per share when the team settled; null while still trading. */
    private Long settledValue;
    private LocalDateTime settledAt;

    private LocalDateTime updatedAt;

    public boolean isSettled() { return settledValue != null; }

    public boolean madePlayoffs() { return Boolean.TRUE.equals(madePlayoffs); }
    public boolean wonWildCard() { return Boolean.TRUE.equals(wonWildCard); }
    public boolean wonDivisional() { return Boolean.TRUE.equals(wonDivisional); }
    public boolean wonConference() { return Boolean.TRUE.equals(wonConference); }
    public boolean wonSuperBowl() { return Boolean.TRUE.equals(wonSuperBowl); }
    public boolean eliminated() { return Boolean.TRUE.equals(eliminated); }

    public String record() {
        int w = wins == null ? 0 : wins;
        int l = losses == null ? 0 : losses;
        int t = ties == null ? 0 : ties;
        return t > 0 ? w + "-" + l + "-" + t : w + "-" + l;
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getLeague() { return league == null ? League.NFL : league; }
    public void setLeague(String league) { this.league = league; }

    public String getAbbreviation() { return abbreviation; }
    public void setAbbreviation(String abbreviation) { this.abbreviation = abbreviation; }

    public String getDisplayName() { return displayName; }
    public void setDisplayName(String displayName) { this.displayName = displayName; }

    public String getShortName() { return shortName; }
    public void setShortName(String shortName) { this.shortName = shortName; }

    public String getConference() { return conference; }
    public void setConference(String conference) { this.conference = conference; }

    public Integer getWins() { return wins; }
    public void setWins(Integer wins) { this.wins = wins; }

    public Integer getLosses() { return losses; }
    public void setLosses(Integer losses) { this.losses = losses; }

    public Integer getTies() { return ties; }
    public void setTies(Integer ties) { this.ties = ties; }

    public Integer getPlayoffSeed() { return playoffSeed; }
    public void setPlayoffSeed(Integer playoffSeed) { this.playoffSeed = playoffSeed; }

    public void setMadePlayoffs(Boolean v) { this.madePlayoffs = v; }
    public void setWonWildCard(Boolean v) { this.wonWildCard = v; }
    public void setWonDivisional(Boolean v) { this.wonDivisional = v; }
    public void setWonConference(Boolean v) { this.wonConference = v; }
    public void setWonSuperBowl(Boolean v) { this.wonSuperBowl = v; }
    public void setEliminated(Boolean v) { this.eliminated = v; }

    public Long getSettledValue() { return settledValue; }
    public void setSettledValue(Long settledValue) { this.settledValue = settledValue; }

    public LocalDateTime getSettledAt() { return settledAt; }
    public void setSettledAt(LocalDateTime settledAt) { this.settledAt = settledAt; }

    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
