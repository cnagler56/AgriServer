package com.home.playoffs;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.home.playoffs.EspnClient.CfpGame;
import com.home.playoffs.EspnClient.Game;
import com.home.playoffs.EspnClient.Scoreboard;
import com.home.playoffs.EspnClient.Side;
import com.home.playoffs.EspnClient.StandingRow;

/**
 * Pulls teams, standings and playoff results from ESPN and applies them.
 *
 * There's no timer: a sync runs in the background when someone opens the game
 * and the last sync is over 10 minutes old, or when the commissioner clicks
 * Sync. That keeps the backend free to sleep on Railway when nobody is playing.
 *
 * What a sync does:
 *   1. Upserts all 32 teams with record, conference and current playoff seed.
 *   2. Once all six Wild Card games have real teams, sets the 14-team field
 *      (those 12 plus the two top seeds). The top seeds get the Wild Card points
 *      if a bye counts as a win. The 18 other teams pay out 0.
 *   3. For each finished playoff game, marks the winner's round and knocks out
 *      the loser, which pays the loser out at what it has earned.
 */
@Service
public class PlayoffSyncService {

    private static final Logger log = LoggerFactory.getLogger(PlayoffSyncService.class);
    private static final Duration STALE_AFTER = Duration.ofMinutes(10);
    private static final int[] POSTSEASON_WEEKS = { 1, 2, 3, 5 };
    private static final int WILD_CARD_GAMES = 6;

    private final EspnClient espn;
    private final PlayoffMarketService market;
    private final PlayoffResultsService results;
    private final PlayoffSettingsService settings;
    private final NflTeamRepository teams;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "playoffs-espn-sync");
        t.setDaemon(true);
        return t;
    });

    public PlayoffSyncService(EspnClient espn, PlayoffMarketService market, PlayoffResultsService results,
                              PlayoffSettingsService settings, NflTeamRepository teams) {
        this.espn = espn;
        this.market = market;
        this.results = results;
        this.settings = settings;
        this.teams = teams;
    }

    /** Start a background sync if the data is stale. Returns immediately. */
    public void syncIfStale() {
        LocalDateTime last = settings.get().getLastSyncAt();
        if (last != null && last.isAfter(LocalDateTime.now().minus(STALE_AFTER))) return;
        if (!running.compareAndSet(false, true)) return;
        executor.submit(() -> {
            try {
                runSync();
            } catch (Exception e) {
                log.warn("[PLAYOFFS] background ESPN sync failed: {}", e.getMessage());
            } finally {
                running.set(false);
            }
        });
    }

    /** Sync right now (commissioner button). Returns a summary of what changed. */
    public String syncNow() {
        if (!running.compareAndSet(false, true))
            throw PlayoffException.badRequest("A sync is already running. Try again in a moment.");
        try {
            return runSync();
        } catch (PlayoffException e) {
            throw e;
        } catch (Exception e) {
            throw PlayoffException.badRequest("ESPN sync failed: " + e.getMessage());
        } finally {
            running.set(false);
        }
    }

    /** Whether the game has any teams yet (the first sync loads them). */
    public boolean hasTeams() {
        return teams.count() > 0;
    }

    private String runSync() {
        int season = settings.get().getSeason();
        List<StandingRow> standings;
        Map<Integer, List<Game>> postseason = new LinkedHashMap<>();
        try {
            // Network calls happen outside the market lock so trading isn't held up.
            standings = espn.standings(season);
            for (int week : POSTSEASON_WEEKS) {
                Scoreboard sb = espn.postseasonWeek(season, week);
                boolean sameSeason = sb.seasonYear() == 0 || sb.seasonYear() == season;
                postseason.put(week, sameSeason ? sb.games() : List.of());
            }
        } catch (Exception e) {
            recordSync("ESPN sync failed: " + e.getMessage());
            throw e;
        }
        // College is fetched separately so a problem there never blocks the NFL sync.
        List<CfpGame> cfp;
        String cfpProblem = null;
        try {
            cfp = espn.cfpGames(season);
        } catch (Exception e) {
            cfp = List.of();
            cfpProblem = e.getMessage();
        }
        final List<CfpGame> cfpGames = cfp;
        final String cfpError = cfpProblem;
        return market.locked(() -> apply(standings, postseason, cfpGames, cfpError));
    }

    private void recordSync(String message) {
        market.locked(() -> {
            PlayoffSettings s = settings.get();
            s.setLastSyncAt(LocalDateTime.now());
            s.setLastSyncMessage(truncate(message));
            settings.save(s);
            return null;
        });
    }

    private String apply(List<StandingRow> standings, Map<Integer, List<Game>> postseason,
                         List<CfpGame> cfpGames, String cfpError) {
        PlayoffSettings s = settings.get();
        LocalDateTime now = LocalDateTime.now();
        Map<Long, NflTeam> byId = new HashMap<>();
        for (NflTeam t : teams.findAll()) byId.put(t.getId(), t);

        int added = 0;
        for (StandingRow row : standings) {
            NflTeam t = byId.get(row.teamId());
            if (t == null) {
                t = new NflTeam();
                t.setId(row.teamId());
                added++;
            }
            t.setLeague(League.NFL);
            t.setAbbreviation(row.abbreviation());
            t.setDisplayName(row.displayName());
            t.setShortName(row.shortName());
            t.setConference(row.conference());
            t.setWins(row.wins());
            t.setLosses(row.losses());
            t.setTies(row.ties());
            // Seeds keep moving during the season; freeze them once the field is set.
            if (!Boolean.TRUE.equals(s.getFieldSet())) t.setPlayoffSeed(row.seed());
            t.setUpdatedAt(now);
            byId.put(t.getId(), teams.save(t));
        }

        StringBuilder msg = new StringBuilder("Synced " + standings.size() + " teams");
        if (added > 0) msg.append(" (").append(added).append(" new)");

        // 2. Playoff field.
        if (!Boolean.TRUE.equals(s.getFieldSet())) {
            List<Game> wildCard = postseason.getOrDefault(1, List.of()).stream()
                .filter(Game::bothTeamsKnown)
                .filter(g -> byId.containsKey(g.home().teamId()) && byId.containsKey(g.away().teamId()))
                .toList();
            if (wildCard.size() >= WILD_CARD_GAMES) {
                Set<Long> field = new HashSet<>();
                for (Game g : wildCard) {
                    field.add(g.home().teamId());
                    field.add(g.away().teamId());
                }
                Set<Long> byes = new HashSet<>();
                for (NflTeam t : byId.values()) {
                    if (League.isNfl(t) && Integer.valueOf(1).equals(t.getPlayoffSeed()) && !field.contains(t.getId())) byes.add(t.getId());
                }
                field.addAll(byes);
                if (field.size() == PlayoffResultsService.PLAYOFF_FIELD_SIZE) {
                    for (Long id : field) {
                        NflTeam t = byId.get(id);
                        t.setMadePlayoffs(true);
                        if (byes.contains(id) && Boolean.TRUE.equals(s.getByeCountsAsWin())) t.setWonWildCard(true);
                        t.setUpdatedAt(now);
                        teams.save(t);
                    }
                    s.setFieldSet(true);
                    msg.append("; playoff field set");
                } else {
                    msg.append("; playoff field incomplete (").append(field.size()).append(" teams), not set yet");
                }
            }
        }

        // 3. Finished playoff games.
        int resultsApplied = 0;
        for (Map.Entry<Integer, List<Game>> e : postseason.entrySet()) {
            int week = e.getKey();
            for (Game g : e.getValue()) {
                Side w = g.winner();
                Side l = g.loser();
                if (w == null || l == null || w.teamId() == null || l.teamId() == null) continue;
                NflTeam winner = byId.get(w.teamId());
                NflTeam loser = byId.get(l.teamId());
                if (winner == null || loser == null) continue;
                if (applyGame(week, winner, loser, now)) resultsApplied++;
            }
        }
        if (resultsApplied > 0) msg.append("; ").append(resultsApplied).append(" playoff results applied");

        // 4. College Football Playoff.
        if (cfpError != null) msg.append("; CFP sync failed: ").append(cfpError);
        else applyCfp(cfpGames, byId, s, now, msg);

        int paid = results.settleAllFinal(s);
        if (paid > 0) msg.append("; ").append(paid).append(" teams paid out");

        s.setLastSyncAt(now);
        s.setLastSyncMessage(truncate(msg.toString()));
        settings.save(s);
        log.info("[PLAYOFFS] {}", msg);
        return msg.toString();
    }

    /**
     * College Football Playoff: once all four First Round games have real teams
     * and the four Quarterfinal byes are filled in, add any of the 12 teams not
     * already there (the commissioner may have added some by hand), with seeds
     * from ESPN. Then apply finished CFP games the same way as NFL ones.
     */
    private void applyCfp(List<CfpGame> games, Map<Long, NflTeam> byId, PlayoffSettings s,
                          LocalDateTime now, StringBuilder msg) {
        Map<Long, EspnClient.Side> firstRound = new HashMap<>();
        Map<Long, EspnClient.Side> quarterfinal = new HashMap<>();
        int firstRoundGames = 0;
        for (CfpGame c : games) {
            Game g = c.game();
            if (c.round() == 1 && g.bothTeamsKnown()) {
                firstRoundGames++;
                firstRound.put(g.away().teamId(), g.away());
                firstRound.put(g.home().teamId(), g.home());
            } else if (c.round() == 2) {
                for (EspnClient.Side side : List.of(g.away(), g.home())) {
                    if (side.teamId() != null) quarterfinal.put(side.teamId(), side);
                }
            }
        }
        Map<Long, EspnClient.Side> field = new HashMap<>(firstRound);
        for (Map.Entry<Long, EspnClient.Side> e : quarterfinal.entrySet()) field.putIfAbsent(e.getKey(), e.getValue());

        // Keep records current for teams already in the field (hand-added ones start without one).
        for (EspnClient.Side side : field.values()) {
            NflTeam t = byId.get(League.cfbTeamId(side.teamId()));
            int[] wl = PlayoffResultsService.parseRecord(side.record() == null ? "" : side.record());
            int had = (t == null || t.getWins() == null) ? 0 : t.getWins() + t.getLosses();
            if (t != null && wl[0] + wl[1] > had) {
                t.setWins(wl[0]);
                t.setLosses(wl[1]);
                teams.save(t);
            }
        }

        long inField = byId.values().stream().filter(t -> League.CFB.equals(t.getLeague())).count();
        if (inField < League.CFB_FIELD_SIZE && firstRoundGames == 4 && field.size() == League.CFB_FIELD_SIZE) {
            int added = 0;
            for (EspnClient.Side side : field.values()) {
                long id = League.cfbTeamId(side.teamId());
                if (byId.containsKey(id)) continue;
                NflTeam t = PlayoffResultsService.newCfbTeam(id, side.abbreviation(), side.displayName(),
                    side.shortName(), side.seed(), side.record(), s);
                byId.put(id, teams.save(t));
                added++;
            }
            if (added > 0) msg.append("; CFP field set (").append(added).append(" teams added)");
        }

        int applied = 0;
        for (CfpGame c : games) {
            EspnClient.Side w = c.game().winner();
            EspnClient.Side l = c.game().loser();
            if (w == null || l == null || w.teamId() == null || l.teamId() == null) continue;
            NflTeam winner = byId.get(League.cfbTeamId(w.teamId()));
            NflTeam loser = byId.get(League.cfbTeamId(l.teamId()));
            if (winner == null || loser == null) continue;
            if (applyGame(c.round(), winner, loser, now)) applied++;
        }
        if (applied > 0) msg.append("; ").append(applied).append(" CFP results applied");
    }

    /** Mark one finished game. Returns true if it changed anything. Settled teams are left alone. */
    private boolean applyGame(int week, NflTeam winner, NflTeam loser, LocalDateTime now) {
        boolean changed = false;
        if (!winner.isSettled()) {
            boolean before = switch (week) {
                case 1 -> winner.wonWildCard();
                case 2 -> winner.wonDivisional();
                case 3 -> winner.wonConference();
                case 5 -> winner.wonSuperBowl();
                default -> true;
            };
            if (!before || !winner.madePlayoffs()) {
                winner.setMadePlayoffs(true);
                switch (week) {
                    case 1 -> winner.setWonWildCard(true);
                    case 2 -> winner.setWonDivisional(true);
                    case 3 -> winner.setWonConference(true);
                    case 5 -> winner.setWonSuperBowl(true);
                    default -> { }
                }
                winner.setUpdatedAt(now);
                teams.save(winner);
                changed = true;
            }
        }
        if (!loser.isSettled() && (!loser.eliminated() || !loser.madePlayoffs())) {
            loser.setMadePlayoffs(true);
            loser.setEliminated(true);
            loser.setUpdatedAt(now);
            teams.save(loser);
            changed = true;
        }
        return changed;
    }

    private static String truncate(String s) {
        return s == null || s.length() <= 480 ? s : s.substring(0, 480);
    }
}
