package com.home.playoffs;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.List;

import org.springframework.stereotype.Service;

/**
 * Applies playoff results to teams (from the sync or the commissioner) and
 * pays a team out as soon as its final value is known:
 *   - knocked out of the playoffs: pays what it earned so far,
 *   - won the Super Bowl: pays the full amount,
 *   - missed the playoffs (once the 14-team field is set): pays 0.
 */
@Service
public class PlayoffResultsService {

    static final int PLAYOFF_FIELD_SIZE = 14;

    private final PlayoffMarketService market;
    private final PlayoffSettingsService settings;
    private final NflTeamRepository teams;
    private final PlayoffNotifyService notify;

    public PlayoffResultsService(PlayoffMarketService market, PlayoffSettingsService settings,
                                 NflTeamRepository teams, PlayoffNotifyService notify) {
        this.notify = notify;
        this.market = market;
        this.settings = settings;
        this.teams = teams;
    }

    /** Pay out the team if its final value is known. Call inside {@link PlayoffMarketService#locked}. */
    boolean settleIfFinal(NflTeam team, PlayoffSettings s) {
        if (team.isSettled()) return false;
        boolean fieldSet = Boolean.TRUE.equals(s.getFieldSet());
        boolean missedNfl = League.isNfl(team) && fieldSet && !team.madePlayoffs();
        boolean done = team.eliminated() || team.wonSuperBowl() || missedNfl;
        if (!done) return false;
        market.settleInLock(team, settings.earned(team, s), s);
        return true;
    }

    /** Check every team. Returns how many were paid out. Call inside {@link PlayoffMarketService#locked}. */
    int settleAllFinal(PlayoffSettings s) {
        int n = 0;
        for (NflTeam t : teams.findAll()) if (settleIfFinal(t, s)) n++;
        return n;
    }

    public record ResultsUpdate(
        Boolean madePlayoffs,
        Boolean wonWildCard,
        Boolean wonDivisional,
        Boolean wonConference,
        Boolean wonSuperBowl,
        Boolean eliminated) {}

    /**
     * Commissioner override for one team's results. Each level requires the one
     * before it. If the change makes the team's value final, it pays out at once,
     * and that can't be undone.
     */
    public void setResults(Long teamId, ResultsUpdate r) {
        boolean made = Boolean.TRUE.equals(r.madePlayoffs());
        boolean wc = Boolean.TRUE.equals(r.wonWildCard());
        boolean div = Boolean.TRUE.equals(r.wonDivisional());
        boolean conf = Boolean.TRUE.equals(r.wonConference());
        boolean sb = Boolean.TRUE.equals(r.wonSuperBowl());
        boolean out = Boolean.TRUE.equals(r.eliminated());

        // Divisional doesn't require Wild Card: a top seed's bye may not count as a Wild Card win.
        if ((wc || div) && !made) throw PlayoffException.badRequest("A team can't win a playoff round without making the playoffs.");
        if (conf && !div) throw PlayoffException.badRequest("Winning the Conference needs the Divisional round first.");
        if (sb && !conf) throw PlayoffException.badRequest("Winning the Super Bowl needs the Conference first.");
        if (sb && out) throw PlayoffException.badRequest("The Super Bowl winner can't also be knocked out.");
        if (out && !made) throw PlayoffException.badRequest(
            "Only playoff teams can be knocked out. Teams that miss the playoffs pay 0 once the playoff field is set.");

        market.locked(() -> {
            PlayoffSettings s = settings.get();
            NflTeam t = teams.findById(teamId).orElseThrow(() -> PlayoffException.notFound("No such team."));
            if (t.isSettled()) {
                throw PlayoffException.badRequest("The " + t.getShortName()
                    + " have already been paid out at " + t.getSettledValue() + " per share, so their results are final.");
            }
            Map<Long, String> before = PlayoffNotifyService.resultState(List.of(t));
            t.setMadePlayoffs(made);
            t.setWonWildCard(wc);
            t.setWonDivisional(div);
            t.setWonConference(conf);
            t.setWonSuperBowl(sb);
            t.setEliminated(out);
            t.setUpdatedAt(LocalDateTime.now());
            teams.save(t);
            notify.resultsChanged(before, List.of(t));
            settleIfFinal(t, s);
            return null;
        });
    }

    /**
     * Commissioner override: declare the playoff field set. Requires exactly 14
     * teams marked as making the playoffs; every other team then pays out 0.
     */
    public void markFieldSet() {
        // NFL only: college teams are added already in the CFP, so there's no one to pay 0.
        market.locked(() -> {
            PlayoffSettings s = settings.get();
            if (Boolean.TRUE.equals(s.getFieldSet())) return null;
            List<NflTeam> all = teams.findAll().stream().filter(League::isNfl).toList();
            long in = all.stream().filter(NflTeam::madePlayoffs).count();
            if (in != PLAYOFF_FIELD_SIZE) {
                throw PlayoffException.badRequest("Mark exactly " + PLAYOFF_FIELD_SIZE
                    + " teams as making the playoffs first (currently " + in + ").");
            }
            s.setFieldSet(true);
            settings.save(s);
            settleAllFinal(s);
            return null;
        });
    }

    // ── College Football Playoff field ───────────────────────────────────

    /**
     * Add one CFP team by hand (the sync adds the whole field on its own
     * once the bracket is out). It starts as having made the playoff; a top-4
     * seed also gets the First Round points if a bye counts as a win.
     */
    public void addCfbTeam(FootballData.TeamInfo info, int seed, String record) {
        if (seed < 1 || seed > League.CFB_FIELD_SIZE)
            throw PlayoffException.badRequest("Seed must be 1 to " + League.CFB_FIELD_SIZE + ".");
        market.locked(() -> {
            PlayoffSettings s = settings.get();
            List<NflTeam> field = teams.findAll().stream().filter(t -> League.CFB.equals(t.getLeague())).toList();
            if (field.size() >= League.CFB_FIELD_SIZE)
                throw PlayoffException.badRequest("The CFP field already has " + League.CFB_FIELD_SIZE + " teams.");
            long id = League.cfbTeamId(info.espnId());
            if (field.stream().anyMatch(t -> t.getId() == id))
                throw PlayoffException.badRequest(info.displayName() + " is already in the field.");
            if (field.stream().anyMatch(t -> Integer.valueOf(seed).equals(t.getPlayoffSeed())))
                throw PlayoffException.badRequest("Another team already has seed " + seed + ".");
            teams.save(newCfbTeam(id, info.abbreviation(), info.displayName(), info.shortName(), seed, record, s));
            return null;
        });
    }

    /** Build a CFP team row. Used by the commissioner and the sync. */
    static NflTeam newCfbTeam(long id, String abbr, String displayName, String shortName, Integer seed,
                              String record, PlayoffSettings s) {
        NflTeam t = new NflTeam();
        t.setId(id);
        t.setLeague(League.CFB);
        t.setAbbreviation(abbr);
        t.setDisplayName(displayName);
        t.setShortName(shortName);
        t.setPlayoffSeed(seed);
        int[] wl = parseRecord(record);
        t.setWins(wl[0]);
        t.setLosses(wl[1]);
        t.setTies(0);
        t.setMadePlayoffs(true);
        if (seed != null && seed <= League.CFB_BYES && Boolean.TRUE.equals(s.getByeCountsAsWin())) t.setWonWildCard(true);
        t.setUpdatedAt(LocalDateTime.now());
        return t;
    }

    /** "11-1" -> {11, 1}; anything else -> {0, 0}. */
    static int[] parseRecord(String record) {
        try {
            String[] p = record.trim().split("-");
            return new int[] { Integer.parseInt(p[0]), Integer.parseInt(p[1]) };
        } catch (Exception e) {
            return new int[] { 0, 0 };
        }
    }

    /** Take a CFP team back out, only if nobody has ever ordered or traded it. */
    public void removeCfbTeam(Long teamId) {
        market.locked(() -> {
            NflTeam t = teams.findById(teamId).orElseThrow(() -> PlayoffException.notFound("No such team."));
            if (!League.CFB.equals(t.getLeague()))
                throw PlayoffException.badRequest("Only college teams can be removed.");
            if (market.hasActivity(teamId))
                throw PlayoffException.badRequest(t.getDisplayName() + " already has orders or trades, so it can't be removed.");
            teams.delete(t);
            return null;
        });
    }
}
