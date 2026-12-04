package com.home.playoffs;

import java.time.LocalDate;
import java.time.ZoneId;

import org.springframework.stereotype.Service;

/**
 * Reads and writes the single {@link PlayoffSettings} row and knows the payout
 * rules: how many points a team has earned so far and the most a share can pay.
 */
@Service
public class PlayoffSettingsService {

    static final long SETTINGS_ID = 1L;
    /** Sign-up closes at this many players until the commissioner raises it, to keep hosting costs predictable. */
    static final long DEFAULT_MAX_PLAYERS = 150;
    static final long DEFAULT_STARTING_POINTS = 1_000_000;
    // A champion's share pays 10,000 in total.
    static final long DEFAULT_PAYOUT_PLAYOFFS = 1_000;
    static final long DEFAULT_PAYOUT_WILD_CARD = 1_000;
    static final long DEFAULT_PAYOUT_DIVISIONAL = 2_000;
    static final long DEFAULT_PAYOUT_CONFERENCE = 2_500;
    static final long DEFAULT_PAYOUT_SUPER_BOWL = 3_500;

    private final PlayoffSettingsRepository repo;

    public PlayoffSettingsService(PlayoffSettingsRepository repo) {
        this.repo = repo;
    }

    /**
     * The settings row with every missing value filled in (and saved if anything
     * was missing). Synchronized so two first requests can't both insert row 1.
     */
    public synchronized PlayoffSettings get() {
        PlayoffSettings s = repo.findById(SETTINGS_ID).orElseGet(() -> {
            PlayoffSettings fresh = new PlayoffSettings();
            fresh.setId(SETTINGS_ID);
            return fresh;
        });
        boolean changed = false;
        if (s.getStartingPoints() == null) { s.setStartingPoints(DEFAULT_STARTING_POINTS); changed = true; }
        if (s.getPayoutPlayoffs() == null) { s.setPayoutPlayoffs(DEFAULT_PAYOUT_PLAYOFFS); changed = true; }
        if (s.getPayoutWildCard() == null) { s.setPayoutWildCard(DEFAULT_PAYOUT_WILD_CARD); changed = true; }
        if (s.getPayoutDivisional() == null) { s.setPayoutDivisional(DEFAULT_PAYOUT_DIVISIONAL); changed = true; }
        if (s.getPayoutConference() == null) { s.setPayoutConference(DEFAULT_PAYOUT_CONFERENCE); changed = true; }
        if (s.getPayoutSuperBowl() == null) { s.setPayoutSuperBowl(DEFAULT_PAYOUT_SUPER_BOWL); changed = true; }
        if (s.getByeCountsAsWin() == null) { s.setByeCountsAsWin(Boolean.TRUE); changed = true; }
        if (s.getTradingOpen() == null) { s.setTradingOpen(Boolean.TRUE); changed = true; }
        if (s.getFieldSet() == null) { s.setFieldSet(Boolean.FALSE); changed = true; }
        if (s.getSeason() == null) { s.setSeason(currentSeason()); changed = true; }
        if (s.getHouseEnabled() == null) { s.setHouseEnabled(Boolean.TRUE); changed = true; }
        if (s.getHouseSpreadPercent() == null) { s.setHouseSpreadPercent(8L); changed = true; }
        if (s.getHouseMinShares() == null) { s.setHouseMinShares(5L); changed = true; }
        if (s.getHouseMaxShares() == null) { s.setHouseMaxShares(40L); changed = true; }
        if (s.getHouseMaxPosition() == null) { s.setHouseMaxPosition(300L); changed = true; }
        if (s.getHouseBankroll() == null) { s.setHouseBankroll(100_000_000L); changed = true; }
        if (s.getMaxPlayers() == null) { s.setMaxPlayers(DEFAULT_MAX_PLAYERS); changed = true; }
        return changed ? repo.save(s) : s;
    }

    public PlayoffSettings save(PlayoffSettings s) {
        return repo.save(s);
    }

    /** The most one share can ever pay: a Super Bowl champion's total. */
    public long maxValue(PlayoffSettings s) {
        return s.getPayoutPlayoffs() + s.getPayoutWildCard() + s.getPayoutDivisional()
            + s.getPayoutConference() + s.getPayoutSuperBowl();
    }

    /** Points one share of this team has locked in so far. */
    public long earned(NflTeam t, PlayoffSettings s) {
        long e = 0;
        if (t.madePlayoffs()) e += s.getPayoutPlayoffs();
        if (t.wonWildCard()) e += s.getPayoutWildCard();
        if (t.wonDivisional()) e += s.getPayoutDivisional();
        if (t.wonConference()) e += s.getPayoutConference();
        if (t.wonSuperBowl()) e += s.getPayoutSuperBowl();
        return e;
    }

    /** The most one share of this team can still end up paying. */
    public long maxPossible(NflTeam t, PlayoffSettings s) {
        if (t.isSettled()) return t.getSettledValue();
        if (t.eliminated()) return earned(t, s);
        // NFL teams outside the 14-team field pay 0. College teams only exist once they're in the CFP.
        if (League.isNfl(t) && Boolean.TRUE.equals(s.getFieldSet()) && !t.madePlayoffs()) return 0;
        return maxValue(s);
    }

    /** NFL seasons are named for the year they start: Jan-Feb games belong to last year's season. */
    static int currentSeason() {
        LocalDate today = LocalDate.now(ZoneId.of("America/New_York"));
        return today.getMonthValue() >= 3 ? today.getYear() : today.getYear() - 1;
    }
}
