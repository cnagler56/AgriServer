package com.home.playoffs;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.home.playoffs.EspnClient.FuturesMarket;

/**
 * Expected value of one share of each team, from the betting futures ESPN shows
 * on espn.com/nfl/futures (DraftKings).
 *
 * A share pays each level's points if the team reaches it, so its expected value
 * is the sum over levels of (payout x chance of reaching that level):
 *   level 0  make the playoffs        from the "To Make the Playoffs" odds
 *   level 1  win the Wild Card round  estimated (see below)
 *   level 2  win the Divisional round estimated
 *   level 3  win the Conference       from the conference winner odds
 *   level 4  win the Super Bowl       from the Super Bowl winner odds
 *
 * Odds to chance: -150 means 150/250 = 60%, +400 means 100/500 = 20%. Sportsbook
 * odds add up to more than 100% (their margin), so each level is adjusted (the
 * "power" method, see {@link #fill}) so its chances add up to the number of teams
 * that will actually reach it: 7 playoff teams, 4 Divisional-round teams (3 if a
 * bye doesn't count), 2 conference finalists and 1 conference winner per
 * conference, and 1 champion.
 *
 * There are no odds for the Wild Card and Divisional rounds, so those are
 * estimated in between: assuming the same chance of winning each game, a team's
 * chance falls off evenly (geometrically) from making the playoffs down to winning
 * the conference. Those estimates are then scaled the same way.
 *
 * Levels a team has already reached count as 100%, a team that's out is worth
 * exactly what it paid, and teams missing from the playoff odds (DraftKings
 * pulls near-certain teams) count as in if they hold a top-7 seed, out if not.
 *
 * Odds are fetched on demand and kept for 30 minutes.
 */
@Service
public class PlayoffOddsService {

    private static final Logger log = LoggerFactory.getLogger(PlayoffOddsService.class);
    private static final Duration KEEP_FOR = Duration.ofMinutes(30);
    private static final Duration RETRY_AFTER = Duration.ofMinutes(5);
    private static final int LEVELS = 5;

    private final EspnClient espn;
    private final PlayoffSettingsService settings;
    private final AtomicBoolean refreshing = new AtomicBoolean(false);
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "playoffs-odds");
        t.setDaemon(true);
        return t;
    });

    private volatile RawOdds cached;
    private volatile Instant lastAttempt = Instant.EPOCH;

    public PlayoffOddsService(EspnClient espn, PlayoffSettingsService settings) {
        this.espn = espn;
        this.settings = settings;
    }

    /**
     * American odds per team id for the markets we use: the three NFL markets, and
     * the college championship (keyed by our college team ids, see {@link League}).
     */
    record RawOdds(Map<Long, Integer> playoffs, Map<Long, Integer> conference, Map<Long, Integer> superBowl,
                   Map<Long, Integer> cfbTitle, String source, Instant fetchedAt) {}

    /** Chance of earning each level's payout (0 to 1), and the resulting expected value. */
    public record TeamOdds(double[] chances, long expectedValue) {}

    /** Where the odds came from and when, for the page footnote. Null fields when there are none yet. */
    public PlayoffViews.OddsInfo info() {
        RawOdds r = cached;
        return r == null ? new PlayoffViews.OddsInfo(null, null) : new PlayoffViews.OddsInfo(r.source(), r.fetchedAt());
    }

    /**
     * Make sure odds are loaded. The first time (nothing cached) this waits for
     * ESPN so the page shows values right away; after that a stale cache is
     * refreshed in the background and the old values are used meanwhile.
     */
    public void ensureLoaded() {
        Instant now = Instant.now();
        if (cached != null && cached.fetchedAt().plus(KEEP_FOR).isAfter(now)) return;
        if (lastAttempt.plus(RETRY_AFTER).isAfter(now)) return;
        if (cached == null) {
            refresh();
        } else if (refreshing.compareAndSet(false, true)) {
            executor.submit(() -> {
                try { refresh(); } finally { refreshing.set(false); }
            });
        }
    }

    private void refresh() {
        lastAttempt = Instant.now();
        try {
            int season = settings.get().getSeason();
            Map<Long, Integer> playoffs = Map.of();
            Map<Long, Integer> conference = new HashMap<>();
            Map<Long, Integer> superBowl = Map.of();
            String source = null;
            for (FuturesMarket m : espn.futures(season)) {
                String name = m.name().toLowerCase();
                if ("winLeague".equals(m.type())) {
                    superBowl = m.odds();
                    source = m.provider();
                } else if ("winConference".equals(m.type())) {
                    conference.putAll(m.odds());
                } else if (name.contains("make the playoffs")) {
                    playoffs = m.odds();
                }
            }
            // College: the FBS championship market ("NCAA(F) - Championship", type winLeague).
            Map<Long, Integer> cfbTitle = new HashMap<>();
            try {
                for (FuturesMarket m : espn.futures(League.CFB, season)) {
                    if ("winLeague".equals(m.type())) {
                        m.odds().forEach((espnId, o) -> cfbTitle.put(League.cfbTeamId(espnId), o));
                        if (source == null) source = m.provider();
                    }
                }
            } catch (Exception e) {
                log.warn("[PLAYOFFS] couldn't load college futures odds: {}", e.getMessage());
            }
            if (superBowl.isEmpty() && cfbTitle.isEmpty()) {
                log.warn("[PLAYOFFS] ESPN futures had no Super Bowl or college championship odds for season {}", season);
                return;
            }
            cached = new RawOdds(playoffs, conference, superBowl, cfbTitle, source, Instant.now());
        } catch (Exception e) {
            log.warn("[PLAYOFFS] couldn't load ESPN futures odds: {}", e.getMessage());
        }
    }

    /** Expected value and chances for every team, or an empty map if no odds are loaded. */
    public Map<Long, TeamOdds> compute(List<NflTeam> allTeams, PlayoffSettings s) {
        RawOdds raw = cached;
        if (raw == null) return Map.of();
        long[] pay = { s.getPayoutPlayoffs(), s.getPayoutWildCard(), s.getPayoutDivisional(),
            s.getPayoutConference(), s.getPayoutSuperBowl() };
        Map<Long, TeamOdds> out = new HashMap<>();
        List<NflTeam> nfl = allTeams.stream().filter(League::isNfl).toList();
        List<NflTeam> cfb = allTeams.stream().filter(t -> !League.isNfl(t)).toList();
        if (!nfl.isEmpty() && !raw.superBowl().isEmpty()) out.putAll(computeNfl(nfl, s, raw, pay));
        if (!cfb.isEmpty() && !raw.cfbTitle().isEmpty()) out.putAll(computeCfb(cfb, s, raw, pay));
        return out;
    }

    /**
     * College Football Playoff: every team is already in (level 0 is certain).
     * The title chance (level 4) comes from the championship odds; the First
     * Round, Quarterfinal and Semifinal chances fall off evenly from the last level
     * the team has reached down to its title chance, then are adjusted so 8 teams
     * (4 if a bye doesn't count) win a First Round game or bye, 4 win a
     * Quarterfinal and 2 a Semifinal.
     */
    private Map<Long, TeamOdds> computeCfb(List<NflTeam> teams, PlayoffSettings s, RawOdds raw, long[] pay) {
        boolean byeCounts = Boolean.TRUE.equals(s.getByeCountsAsWin());
        Map<Long, Double[]> known = new HashMap<>();
        for (NflTeam t : teams) {
            Double[] k = knownLevels(t, false, byeCounts);
            boolean bye = t.getPlayoffSeed() != null && t.getPlayoffSeed() <= League.CFB_BYES;
            if (bye && !byeCounts && k[1] == null) k[1] = 0.0;
            known.put(t.getId(), k);
        }
        Map<Long, double[]> p = new HashMap<>();
        for (NflTeam t : teams) p.put(t.getId(), new double[LEVELS]);
        Function<Long, double[]> chances = p::get;

        Map<Long, Double> ones = new HashMap<>();
        for (NflTeam t : teams) ones.put(t.getId(), 1.0);
        fill(teams, 0, teams.size(), ones, id -> 1.0, known, chances);

        Map<Long, Double> titleRaw = new HashMap<>();
        for (NflTeam t : teams) titleRaw.put(t.getId(), odds(raw.cfbTitle(), t.getId()));
        fill(teams, 4, 1, titleRaw, id -> 1.0, known, chances);

        int[] slots = { 0, byeCounts ? 8 : 4, 4, 2 };
        for (int level = 1; level <= 3; level++) {
            Map<Long, Double> rawP = new HashMap<>();
            for (NflTeam t : teams) rawP.put(t.getId(), between(chances.apply(t.getId()), known.get(t.getId()), level, 4));
            final int lv = level;
            fill(teams, level, slots[level], rawP, id -> chances.apply(id)[lv - 1], known, chances);
        }
        return finish(teams, p, pay);
    }

    private Map<Long, TeamOdds> computeNfl(List<NflTeam> teams, PlayoffSettings s, RawOdds raw, long[] pay) {
        boolean fieldSet = Boolean.TRUE.equals(s.getFieldSet());
        boolean byeCounts = Boolean.TRUE.equals(s.getByeCountsAsWin());

        // Known results: 1 = reached, 0 = can't reach any more, null = still open.
        Map<Long, Double[]> known = new HashMap<>();
        for (NflTeam t : teams) known.put(t.getId(), knownLevels(t, fieldSet, byeCounts));

        Map<Long, double[]> p = new HashMap<>();
        for (NflTeam t : teams) p.put(t.getId(), new double[LEVELS]);
        Function<Long, double[]> chances = p::get;

        Map<String, List<NflTeam>> byConf = new HashMap<>();
        for (NflTeam t : teams) byConf.computeIfAbsent(t.getConference() == null ? "?" : t.getConference(), k -> new ArrayList<>()).add(t);

        // Level 0: make the playoffs. 7 per conference.
        for (List<NflTeam> conf : byConf.values()) {
            Map<Long, Double> rawP = new HashMap<>();
            for (NflTeam t : conf) {
                Integer o = raw.playoffs().get(t.getId());
                // Teams missing from this market have been pulled by the sportsbook: near-certain
                // if they hold a playoff seed, near-hopeless if not.
                double guess = o != null ? implied(o)
                    : (t.getPlayoffSeed() != null && t.getPlayoffSeed() <= 7 ? 1.0 : 0.0);
                rawP.put(t.getId(), guess);
            }
            fill(conf, 0, 7, rawP, id -> 1.0, known, chances);
        }
        // Level 3: win the conference. 1 per conference, no more than the playoff chance.
        for (List<NflTeam> conf : byConf.values()) {
            Map<Long, Double> rawP = new HashMap<>();
            for (NflTeam t : conf) rawP.put(t.getId(), odds(raw.conference(), t.getId()));
            fill(conf, 3, 1, rawP, id -> chances.apply(id)[0], known, chances);
        }
        // Level 4: win the Super Bowl. 1 in the league, no more than the conference chance.
        Map<Long, Double> sbRaw = new HashMap<>();
        for (NflTeam t : teams) sbRaw.put(t.getId(), odds(raw.superBowl(), t.getId()));
        fill(teams, 4, 1, sbRaw, id -> chances.apply(id)[3], known, chances);

        // Levels 1 and 2: estimated between the playoff and conference chances.
        for (List<NflTeam> conf : byConf.values()) {
            for (int level = 1; level <= 2; level++) {
                Map<Long, Double> rawP = new HashMap<>();
                for (NflTeam t : conf) rawP.put(t.getId(), between(chances.apply(t.getId()), known.get(t.getId()), level, 3));
                int slots = level == 1 ? (byeCounts ? 4 : 3) : 2;
                final int lv = level;
                fill(conf, level, slots, rawP, id -> chances.apply(id)[lv - 1], known, chances);
            }
        }

        return finish(teams, p, pay);
    }

    /** Put the ladder in order and turn chances into expected values. */
    private static Map<Long, TeamOdds> finish(List<NflTeam> teams, Map<Long, double[]> p, long[] pay) {
        Map<Long, TeamOdds> out = new HashMap<>();
        for (NflTeam t : teams) {
            double[] c = p.get(t.getId());
            // Keep the ladder in order: you can't win a later round more often than an earlier one.
            for (int lv = LEVELS - 2; lv >= 0; lv--) c[lv] = Math.max(c[lv], c[lv + 1]);
            long ev;
            if (t.isSettled()) {
                ev = t.getSettledValue();
            } else {
                double sum = 0;
                for (int lv = 0; lv < LEVELS; lv++) sum += pay[lv] * c[lv];
                ev = Math.round(sum);
            }
            out.put(t.getId(), new TeamOdds(c, ev));
        }
        return out;
    }

    private static Double[] knownLevels(NflTeam t, boolean fieldSet, boolean byeCounts) {
        Double[] k = new Double[LEVELS];
        boolean[] reached = { t.madePlayoffs(), t.wonWildCard(), t.wonDivisional(), t.wonConference(), t.wonSuperBowl() };
        boolean done = t.isSettled() || t.eliminated() || (fieldSet && !t.madePlayoffs());
        for (int lv = 0; lv < LEVELS; lv++) {
            if (reached[lv]) k[lv] = 1.0;
            else if (done) k[lv] = 0.0;
        }
        // A top seed whose bye doesn't count can't earn the Wild Card points.
        if (fieldSet && t.madePlayoffs() && !byeCounts && Integer.valueOf(1).equals(t.getPlayoffSeed()) && k[1] == null) k[1] = 0.0;
        return k;
    }

    /**
     * Set one level's chances for a group of teams. Known results are used as-is.
     * The open teams share the remaining slots using the "power" method: every raw
     * chance is raised to the same power k, chosen so they add up to the slots left.
     * Unlike scaling everyone by the same factor, this takes the sportsbook margin
     * mostly out of long shots and leaves near-certain teams near 100%, which
     * matches how sportsbooks price. Each chance is also capped (e.g. at the chance
     * of the level before).
     */
    private static void fill(List<NflTeam> group, int level, int slots, Map<Long, Double> raw,
                             Function<Long, Double> cap, Map<Long, Double[]> known, Function<Long, double[]> chances) {
        double taken = 0;
        List<Long> open = new ArrayList<>();
        for (NflTeam t : group) {
            Double k = known.get(t.getId())[level];
            if (k != null) {
                chances.apply(t.getId())[level] = k;
                taken += k;
            } else {
                open.add(t.getId());
            }
        }
        if (open.isEmpty()) return;
        double remaining = Math.max(0, slots - taken);
        double[] r = new double[open.size()];
        double[] limit = new double[open.size()];
        for (int i = 0; i < r.length; i++) {
            r[i] = Math.max(0, Math.min(1, raw.getOrDefault(open.get(i), 0.0)));
            limit[i] = Math.max(0, Math.min(1, cap.apply(open.get(i))));
        }
        // total(k) shrinks as k grows, so bisect for the k that lands on the slots left.
        double lo = 0.02, hi = 50;
        double k;
        if (total(r, limit, lo) <= remaining) k = lo;
        else if (total(r, limit, hi) >= remaining) k = hi;
        else {
            for (int i = 0; i < 80; i++) {
                double mid = (lo + hi) / 2;
                if (total(r, limit, mid) > remaining) lo = mid; else hi = mid;
            }
            k = (lo + hi) / 2;
        }
        for (int i = 0; i < r.length; i++) {
            chances.apply(open.get(i))[level] = r[i] <= 0 ? 0 : Math.min(limit[i], Math.pow(r[i], k));
        }
    }

    private static double total(double[] r, double[] limit, double k) {
        double sum = 0;
        for (int i = 0; i < r.length; i++) if (r[i] > 0) sum += Math.min(limit[i], Math.pow(r[i], k));
        return sum;
    }

    /**
     * Geometric estimate for a middle level between the nearest level below that
     * has a value (a reached level counts as 1) and level {@code hi}, whose chance
     * comes from the odds (the conference win for the NFL, the title for college).
     */
    private static double between(double[] c, Double[] known, int level, int hi) {
        if (known[level] != null) return known[level];
        int lo = level - 1;
        while (lo > 0 && known[lo] == null && c[lo] == 0) lo--;
        double pLo = known[lo] != null ? known[lo] : c[lo];
        double pHi = c[hi];
        if (pLo <= 0 || pHi <= 0) return 0;
        double frac = (double) (level - lo) / (hi - lo);
        return Math.pow(pLo, 1 - frac) * Math.pow(pHi, frac);
    }

    private static double odds(Map<Long, Integer> market, Long teamId) {
        Integer o = market.get(teamId);
        return o == null ? 0 : implied(o);
    }

    /** American odds to the chance they imply (before removing the sportsbook margin). */
    static double implied(int american) {
        return american < 0 ? (double) -american / (-american + 100) : 100.0 / (american + 100);
    }
}
