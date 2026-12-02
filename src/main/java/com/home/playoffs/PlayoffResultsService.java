package com.home.playoffs;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.stereotype.Service;

/**
 * Applies playoff results to teams (from the ESPN sync or the commissioner) and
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

    public PlayoffResultsService(PlayoffMarketService market, PlayoffSettingsService settings,
                                 NflTeamRepository teams) {
        this.market = market;
        this.settings = settings;
        this.teams = teams;
    }

    /** Pay out the team if its final value is known. Call inside {@link PlayoffMarketService#locked}. */
    boolean settleIfFinal(NflTeam team, PlayoffSettings s) {
        if (team.isSettled()) return false;
        boolean fieldSet = Boolean.TRUE.equals(s.getFieldSet());
        boolean done = team.eliminated() || team.wonSuperBowl() || (fieldSet && !team.madePlayoffs());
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
            t.setMadePlayoffs(made);
            t.setWonWildCard(wc);
            t.setWonDivisional(div);
            t.setWonConference(conf);
            t.setWonSuperBowl(sb);
            t.setEliminated(out);
            t.setUpdatedAt(LocalDateTime.now());
            teams.save(t);
            settleIfFinal(t, s);
            return null;
        });
    }

    /**
     * Commissioner override: declare the playoff field set. Requires exactly 14
     * teams marked as making the playoffs; every other team then pays out 0.
     */
    public void markFieldSet() {
        market.locked(() -> {
            PlayoffSettings s = settings.get();
            if (Boolean.TRUE.equals(s.getFieldSet())) return null;
            List<NflTeam> all = teams.findAll();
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
}
