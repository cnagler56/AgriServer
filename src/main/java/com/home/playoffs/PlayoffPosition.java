package com.home.playoffs;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

/** How many shares (or option contracts) of a team a player holds. Negative means short. Rows at 0 are deleted. */
@Entity
@Table(
    name = "playoff_positions",
    indexes = {
        @Index(name = "idx_playoff_positions_player_team_inst", columnList = "playerId,teamId,instrument", unique = true),
        @Index(name = "idx_playoff_positions_team", columnList = "teamId")
    }
)
public class PlayoffPosition {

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

    public Long getId() { return id; }

    public Long getPlayerId() { return playerId; }
    public void setPlayerId(Long playerId) { this.playerId = playerId; }

    public Long getTeamId() { return teamId; }
    public void setTeamId(Long teamId) { this.teamId = teamId; }

    public String getInstrument() { return instrument == null ? Instrument.SHARES_CODE : instrument; }
    public void setInstrument(String instrument) { this.instrument = instrument; }

    public long getQuantity() { return quantity == null ? 0 : quantity; }
    public void setQuantity(Long quantity) { this.quantity = quantity; }
}
