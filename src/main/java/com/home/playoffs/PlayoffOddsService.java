package com.home.playoffs;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.home.playoffs.EspnClient.Game;
import com.home.playoffs.EspnClient.Scoreboard;

/**
 * Expected value of one share of each team, from our own model ("Gridiron power
 * ratings"). No betting odds are used.
 *
 * A share pays each level's points if the team reaches it, so its expected value
 * is the sum over levels of (payout x chance of reaching that level).
 *
 * 1. Power ratings (Elo). Every team has a rating; 1500 is average. After each
 *    game the winner takes points from the loser: more for an upset, more for a
 *    bigger margin (with diminishing returns, and less credit when a much stronger
 *    team runs up the score). The home team gets a bonus worth about 2.5 points
 *    on the field (none at neutral sites). A season starts from last season's
 *    final ratings pulled a third of the way back to average (college 40%, since
 *    rosters turn over faster). College teams outside FBS start at 1200.
 *
 * 2. Simulation. The rest of the season is played out {@link Tuning#sims} times
 *    using those ratings, each run with a little random error added to every
 *    rating (ratings are estimates). NFL: remaining regular-season games, then
 *    seeding (4 division winners, then 3 wild cards per conference, ties broken
 *    at random), then the playoffs with the higher seed at home and a neutral
 *    Super Bowl. Once the field is set the real seeds are used. College: the
 *    12-team bracket (first round at the higher seed, then neutral sites).
 *    Games already played keep their real result.
 *
 * 3. A team's chance at each level is the share of runs in which it got there.
 *    Because every run has exactly the right number of teams at each level, the
 *    chances add up correctly (14 playoff teams, 1 champion, and so on).
 *
 * Game data is fetched from ESPN in the background and kept for 30 minutes.
 * Simulations are rerun when the data or any team's results change.
 */
@Service
public class PlayoffOddsService {

    private static final Logger log = LoggerFactory.getLogger(PlayoffOddsService.class);
    private static final Duration KEEP_FOR = Duration.ofMinutes(30);
    private static final Duration RETRY_AFTER = Duration.ofMinutes(5);
    private static final int LEVELS = 5;
    /** A college team with fewer games than this in the FBS feed is an FCS team. */
    private static final int MIN_FBS_GAMES = 5;
    static final String SOURCE = "Gridiron power ratings";

    /**
     * k: how far ratings move per game. homeField: home bonus in rating points
     * (25 rating points is about 1 point on the scoreboard). regress: how much
     * of last season's rating gap to average is dropped. newTeam: starting rating
     * for a team with no history (college: FCS opponents). noise: random error
     * added to each rating in each run. sims: how many runs.
     */
    record Tuning(double k, double homeField, double regress, double mean, double newTeam, double noise, int sims) {}

    static final Tuning NFL_TUNING = new Tuning(20, 48, 1.0 / 3, 1505, 1500, 35, 10_000);
    static final Tuning CFB_TUNING = new Tuning(25, 55, 0.4, 1500, 1200, 45, 20_000);

    /** One game, with our team ids (college ids offset, see {@link League}). */
    record G(String id, String date, long home, long away, boolean neutral, int homeScore, int awayScore,
             boolean completed, boolean postseason) {}

    record Rated(Map<Long, Double> elo, Map<Long, Integer> games) {}

    /** Ratings now, the regular-season games still to play, points so far (win 1, tie 0.5), NFL divisions. */
    record LeagueData(Map<Long, Double> elo, List<G> remaining, Map<Long, Double> points,
                      Map<Long, String> divisions) {}

    record ModelData(int season, LeagueData nfl, LeagueData cfb, Instant fetchedAt) {}

    /** What the simulation needs to know about a team, copied so it can run in the background. */
    record T(long id, String conference, Integer seed, boolean made, boolean[] won, boolean out) {}

    private record Sim(String fingerprint, Map<Long, double[]> chances) {}

    /** Chance of earning each level's payout (0 to 1), and the resulting expected value. */
    public record TeamOdds(double[] chances, long expectedValue) {}

    private final EspnClient espn;
    private final PlayoffSettingsService settings;
    private final AtomicBoolean refreshing = new AtomicBoolean(false);
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> daemon(r, "playoffs-odds"));
    private final ExecutorService simExecutor = Executors.newSingleThreadExecutor(r -> daemon(r, "playoffs-sim"));
    private final ExecutorService fetchPool = Executors.newFixedThreadPool(6, r -> daemon(r, "playoffs-fetch"));
    /** Last season's final ratings (already pulled toward average), by league + season. They don't change. */
    private final Map<String, Map<Long, Double>> priorRatings = new ConcurrentHashMap<>();
    private final Map<String, Sim> sims = new ConcurrentHashMap<>();
    private final Set<String> simRunning = ConcurrentHashMap.newKeySet();

    private volatile ModelData data;
    private volatile Instant lastAttempt = Instant.EPOCH;

    public PlayoffOddsService(EspnClient espn, PlayoffSettingsService settings) {
        this.espn = espn;
        this.settings = settings;
    }

    private static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    /** Where the values come from and when the game data was last updated. Null fields until loaded. */
    public PlayoffViews.OddsInfo info() {
        ModelData d = data;
        return d == null ? new PlayoffViews.OddsInfo(null, null) : new PlayoffViews.OddsInfo(SOURCE, d.fetchedAt());
    }

    /**
     * Make sure game data is loaded. The first time this waits (a few seconds) so
     * the page shows values right away; after that stale data is refreshed in the
     * background and the old data is used meanwhile.
     */
    public void ensureLoaded() {
        Instant now = Instant.now();
        ModelData d = data;
        if (d != null && d.fetchedAt().plus(KEEP_FOR).isAfter(now)) return;
        if (lastAttempt.plus(RETRY_AFTER).isAfter(now)) return;
        if (d == null) {
            synchronized (this) {
                if (data == null && !lastAttempt.plus(RETRY_AFTER).isAfter(Instant.now())) refresh();
            }
        } else if (refreshing.compareAndSet(false, true)) {
            executor.submit(() -> {
                try { refresh(); } finally { refreshing.set(false); }
            });
        }
    }

    private void refresh() {
        lastAttempt = Instant.now();
        int season = settings.get().getSeason();
        LeagueData nfl = null, cfb = null;
        try {
            nfl = load(League.NFL, season);
        } catch (Exception e) {
            log.warn("[PLAYOFFS] couldn't load NFL games for the power ratings: {}", e.getMessage());
        }
        try {
            cfb = load(League.CFB, season);
        } catch (Exception e) {
            log.warn("[PLAYOFFS] couldn't load college games for the power ratings: {}", e.getMessage());
        }
        ModelData old = data;
        if (old != null && old.season() == season) {
            if (nfl == null) nfl = old.nfl();
            if (cfb == null) cfb = old.cfb();
        }
        if (nfl == null && cfb == null) return;
        data = new ModelData(season, nfl, cfb, Instant.now());
    }

    // ------------------------------------------------------------------ ratings

    private LeagueData load(String league, int season) throws Exception {
        Tuning t = tuning(league);
        Map<Long, Double> start = preseason(league, season, t);
        List<G> games = fetchSeason(league, season);
        Rated rated = rate(games, start, t);
        Map<Long, Double> elo = new HashMap<>(start);
        elo.putAll(rated.elo());
        List<G> remaining = games.stream().filter(g -> !g.completed() && !g.postseason()).toList();
        Map<Long, Double> points = new HashMap<>();
        for (G g : games) {
            if (!g.completed() || g.postseason()) continue;
            int m = g.homeScore() - g.awayScore();
            points.merge(g.home(), m > 0 ? 1 : m == 0 ? 0.5 : 0, Double::sum);
            points.merge(g.away(), m < 0 ? 1 : m == 0 ? 0.5 : 0, Double::sum);
        }
        Map<Long, String> divisions = Map.of();
        if (League.NFL.equals(league)) {
            try {
                divisions = espn.nflDivisions(season);
            } catch (Exception e) {
                log.warn("[PLAYOFFS] couldn't load NFL divisions: {}", e.getMessage());
            }
        }
        return new LeagueData(elo, remaining, points, divisions);
    }

    /** Last season's final ratings, pulled part of the way back to average. Empty if they can't be loaded. */
    private Map<Long, Double> preseason(String league, int season, Tuning t) {
        String key = league + (season - 1);
        Map<Long, Double> prior = priorRatings.get(key);
        if (prior != null) return prior;
        try {
            Rated last = rate(fetchSeason(league, season - 1), Map.of(), t);
            Map<Long, Double> out = new HashMap<>();
            last.elo().forEach((id, r) -> {
                if (last.games().getOrDefault(id, 0) >= MIN_FBS_GAMES) out.put(id, t.mean() + (r - t.mean()) * (1 - t.regress()));
            });
            if (!out.isEmpty()) priorRatings.put(key, out);
            return out;
        } catch (Exception e) {
            log.warn("[PLAYOFFS] couldn't load last season's {} games: {}", league, e.getMessage());
            return Map.of();
        }
    }

    /** Every game of the season (scheduled and played), oldest first. */
    private List<G> fetchSeason(String league, int season) throws Exception {
        boolean cfb = League.CFB.equals(league);
        List<int[]> weeks = new ArrayList<>(); // {seasonType, week}
        if (cfb) {
            for (int w = 1; w <= 16; w++) weeks.add(new int[] { 2, w });
            weeks.add(new int[] { 3, 0 });
        } else {
            for (int w = 1; w <= 18; w++) weeks.add(new int[] { 2, w });
            for (int w : new int[] { 1, 2, 3, 5 }) weeks.add(new int[] { 3, w }); // week 4 is the Pro Bowl
        }
        List<Future<Scoreboard>> pending = new ArrayList<>();
        for (int[] wk : weeks) pending.add(fetchPool.submit(() -> espn.weekGames(league, season, wk[0], wk[1])));
        Map<String, G> out = new LinkedHashMap<>();
        for (int i = 0; i < weeks.size(); i++) {
            Scoreboard sb = pending.get(i).get(60, TimeUnit.SECONDS);
            int type = weeks.get(i)[0];
            // ESPN answers a week it doesn't have with some other week; skip those.
            if (sb.seasonYear() != 0 && sb.seasonYear() != season) continue;
            if (sb.seasonType() != 0 && sb.seasonType() != type) continue;
            for (Game g : sb.games()) {
                if (!g.bothTeamsKnown()) continue;
                long h = g.home().teamId(), a = g.away().teamId();
                if (cfb) {
                    h = League.cfbTeamId(h);
                    a = League.cfbTeamId(a);
                }
                out.putIfAbsent(g.id(), new G(g.id(), g.date(), h, a, g.neutral(), score(g.home()), score(g.away()),
                    g.completed(), type == 3));
            }
        }
        List<G> list = new ArrayList<>(out.values());
        list.sort(Comparator.comparing(G::date).thenComparing(G::id));
        return list;
    }

    private static int score(EspnClient.Side s) {
        try {
            return Integer.parseInt(s.score().trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Run the season's played games, in order, through the rating formula. */
    static Rated rate(List<G> games, Map<Long, Double> start, Tuning t) {
        Map<Long, Integer> count = new HashMap<>();
        for (G g : games) {
            count.merge(g.home(), 1, Integer::sum);
            count.merge(g.away(), 1, Integer::sum);
        }
        Map<Long, Double> elo = new HashMap<>();
        count.forEach((id, n) -> {
            Double s0 = start.get(id);
            elo.put(id, s0 != null ? s0 : n >= MIN_FBS_GAMES ? t.mean() : t.newTeam());
        });
        for (G g : games) {
            if (!g.completed()) continue;
            double eh = elo.get(g.home()), ea = elo.get(g.away());
            double diff = eh - ea + (g.neutral() ? 0 : t.homeField());
            double expected = winChance(diff);
            int margin = g.homeScore() - g.awayScore();
            double result = margin > 0 ? 1 : margin < 0 ? 0 : 0.5;
            // Bigger wins count more, with diminishing returns, and less when the favorite runs it up.
            double mult = margin == 0 ? 1
                : Math.log(Math.abs(margin) + 1) * 2.2 / Math.max(0.5, (margin > 0 ? diff : -diff) * 0.001 + 2.2);
            double shift = t.k() * mult * (result - expected);
            elo.put(g.home(), eh + shift);
            elo.put(g.away(), ea - shift);
        }
        return new Rated(elo, count);
    }

    /** Chance the first team wins, given its rating edge (home bonus included). */
    static double winChance(double ratingEdge) {
        return 1 / (1 + Math.pow(10, -ratingEdge / 400));
    }

    private static Tuning tuning(String league) {
        return League.CFB.equals(league) ? CFB_TUNING : NFL_TUNING;
    }

    // ------------------------------------------------------------------ values

    /** Expected value and chances for every team, or an empty map if no game data is loaded yet. */
    public Map<Long, TeamOdds> compute(List<NflTeam> allTeams, PlayoffSettings s) {
        ModelData d = data;
        if (d == null) return Map.of();
        long[] pay = { s.getPayoutPlayoffs(), s.getPayoutWildCard(), s.getPayoutDivisional(),
            s.getPayoutConference(), s.getPayoutSuperBowl() };
        boolean fieldSet = Boolean.TRUE.equals(s.getFieldSet());
        boolean byeCounts = Boolean.TRUE.equals(s.getByeCountsAsWin());
        Map<Long, TeamOdds> out = new HashMap<>();
        List<NflTeam> nfl = allTeams.stream().filter(League::isNfl).toList();
        List<NflTeam> cfb = allTeams.stream().filter(t -> !League.isNfl(t)).toList();
        if (!nfl.isEmpty() && d.nfl() != null) {
            out.putAll(finish(nfl, chances(League.NFL, nfl, d, fieldSet, byeCounts), pay, true, fieldSet, byeCounts));
        }
        if (!cfb.isEmpty() && d.cfb() != null) {
            out.putAll(finish(cfb, chances(League.CFB, cfb, d, fieldSet, byeCounts), pay, false, false, byeCounts));
        }
        return out;
    }

    /**
     * Simulated chances for a league. Reuses the last run if nothing has changed.
     * If something has, the first run waits; later reruns happen in the background
     * and the previous chances (with new results laid over them) are used meanwhile.
     */
    private Map<Long, double[]> chances(String league, List<NflTeam> teams, ModelData d, boolean fieldSet, boolean byeCounts) {
        List<T> state = teams.stream().map(PlayoffOddsService::state).sorted(Comparator.comparingLong(T::id)).toList();
        String fp = fingerprint(league, state, d, fieldSet, byeCounts);
        Sim cur = sims.get(league);
        if (cur != null && cur.fingerprint().equals(fp)) return cur.chances();
        if (cur == null) {
            Sim fresh = new Sim(fp, simulate(league, state, d, fieldSet, byeCounts, fp.hashCode()));
            sims.put(league, fresh);
            return fresh.chances();
        }
        if (simRunning.add(league)) {
            simExecutor.submit(() -> {
                try {
                    sims.put(league, new Sim(fp, simulate(league, state, d, fieldSet, byeCounts, fp.hashCode())));
                } catch (Exception e) {
                    log.warn("[PLAYOFFS] {} simulation failed: {}", league, e.getMessage());
                } finally {
                    simRunning.remove(league);
                }
            });
        }
        return cur.chances();
    }

    private static T state(NflTeam t) {
        return new T(t.getId(), t.getConference() == null ? "?" : t.getConference(), t.getPlayoffSeed(), t.madePlayoffs(),
            new boolean[] { t.wonWildCard(), t.wonDivisional(), t.wonConference(), t.wonSuperBowl() },
            t.eliminated() || t.isSettled());
    }

    private static String fingerprint(String league, List<T> teams, ModelData d, boolean fieldSet, boolean byeCounts) {
        StringBuilder b = new StringBuilder(league).append(d.fetchedAt()).append(fieldSet).append(byeCounts);
        for (T t : teams) {
            b.append('|').append(t.id()).append(t.conference()).append(t.seed()).append(t.made() ? 'm' : '-')
                .append(t.out() ? 'x' : '-');
            for (boolean w : t.won()) b.append(w ? '1' : '0');
        }
        return b.toString();
    }

    Map<Long, double[]> simulate(String league, List<T> teams, ModelData d, boolean fieldSet, boolean byeCounts, long seed) {
        boolean cfb = League.CFB.equals(league);
        Simulator sim = new Simulator(teams, cfb ? d.cfb() : d.nfl(), tuning(league), byeCounts, seed);
        long[][] tally = cfb ? sim.runCfb() : sim.runNfl(fieldSet);
        Map<Long, double[]> out = new HashMap<>();
        for (int i = 0; i < teams.size(); i++) {
            double[] c = new double[LEVELS];
            for (int lv = 0; lv < LEVELS; lv++) c[lv] = (double) tally[i][lv] / sim.t.sims();
            out.put(teams.get(i).id(), c);
        }
        return out;
    }

    /** Lay known results over the chances, keep the ladder in order, and turn chances into expected values. */
    private static Map<Long, TeamOdds> finish(List<NflTeam> teams, Map<Long, double[]> sim, long[] pay, boolean nfl,
                                              boolean fieldSet, boolean byeCounts) {
        Map<Long, TeamOdds> out = new HashMap<>();
        for (NflTeam t : teams) {
            double[] from = sim.get(t.getId());
            double[] c = from == null ? new double[LEVELS] : from.clone();
            Double[] k = knownLevels(t, nfl && fieldSet, byeCounts);
            if (!nfl && !byeCounts && t.getPlayoffSeed() != null && t.getPlayoffSeed() <= League.CFB_BYES && k[1] == null) k[1] = 0.0;
            if (!nfl && k[0] == null) k[0] = 1.0; // a college team is only listed once it's in the field
            for (int lv = 0; lv < LEVELS; lv++) if (k[lv] != null) c[lv] = k[lv];
            // You can't win a later round more often than an earlier one.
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

    /** Known results: 1 = reached, 0 = can't reach any more, null = still open. */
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

    // ------------------------------------------------------------------ simulation

    /** Plays out the rest of a season many times. tally[team][level] counts runs reaching each level. */
    static final class Simulator {
        final List<T> teams;
        final LeagueData data;
        final Tuning t;
        final boolean byeCounts;
        final SplittableRandom rnd;
        final double[] base;
        final double[] r;
        final long[][] tally;

        Simulator(List<T> teams, LeagueData data, Tuning t, boolean byeCounts, long seed) {
            this.teams = teams;
            this.data = data;
            this.t = t;
            this.byeCounts = byeCounts;
            this.rnd = new SplittableRandom(seed);
            int n = teams.size();
            base = new double[n];
            r = new double[n];
            tally = new long[n][LEVELS];
            for (int i = 0; i < n; i++) base[i] = data.elo().getOrDefault(teams.get(i).id(), t.mean());
        }

        private void jitter() {
            for (int i = 0; i < r.length; i++) r[i] = base[i] + rnd.nextGaussian() * t.noise();
        }

        private void count(int team, int level) {
            if (team >= 0) tally[team][level]++;
        }

        /** -1 is an empty bracket slot (college field not filled yet): an average team that counts for nothing. */
        private double rating(int i) {
            return i >= 0 ? r[i] : t.mean();
        }

        /** +1 the team is known to have won this playoff round, -1 known to be out, 0 not played yet. Round 0 is the regular season. */
        private int forced(int i, int round) {
            if (i < 0 || round == 0) return 0;
            T x = teams.get(i);
            if (x.won()[round - 1]) return 1;
            return x.out() ? -1 : 0;
        }

        /** Play one game. home: +1 team a hosts, -1 team b hosts, 0 neutral. True if team a wins. */
        private boolean aWins(int a, int b, int home, int round) {
            int fa = forced(a, round), fb = forced(b, round);
            if (fa > 0 || fb < 0) return true;
            if (fb > 0 || fa < 0) return false;
            double edge = rating(a) - rating(b) + home * t.homeField();
            return rnd.nextDouble() < winChance(edge);
        }

        // ---- NFL

        long[][] runNfl(boolean fieldSet) {
            int n = teams.size();
            Map<Long, Integer> idx = new HashMap<>();
            for (int i = 0; i < n; i++) idx.put(teams.get(i).id(), i);
            List<String> confs = new ArrayList<>(new TreeSet<>(teams.stream().map(T::conference).toList()));

            // The real seeds, once the field is set and complete.
            Map<String, int[]> stored = new HashMap<>();
            if (fieldSet) {
                for (String c : confs) {
                    int[] s = new int[8];
                    Arrays.fill(s, -1);
                    for (int i = 0; i < n; i++) {
                        T x = teams.get(i);
                        if (x.conference().equals(c) && x.made() && x.seed() != null && x.seed() >= 1 && x.seed() <= 7) s[x.seed()] = i;
                    }
                    boolean full = true;
                    for (int k = 1; k <= 7; k++) full &= s[k] >= 0;
                    if (full) stored.put(c, s);
                }
            }
            boolean useStored = fieldSet && stored.size() == confs.size();

            // Remaining regular-season games between teams we know.
            List<int[]> games = new ArrayList<>(); // {home, away, homeSign}
            for (G g : data.remaining()) {
                Integer h = idx.get(g.home()), a = idx.get(g.away());
                if (h != null && a != null) games.add(new int[] { h, a, g.neutral() ? 0 : 1 });
            }
            double[] points0 = new double[n];
            String[] division = new String[n];
            for (int i = 0; i < n; i++) {
                T x = teams.get(i);
                points0[i] = data.points().getOrDefault(x.id(), 0.0);
                division[i] = data.divisions().get(x.id());
            }
            boolean haveDivisions = Arrays.stream(division).allMatch(v -> v != null);

            double[] pts = new double[n];
            for (int run = 0; run < t.sims(); run++) {
                jitter();
                Map<String, int[]> seeds;
                if (useStored) {
                    seeds = stored;
                } else {
                    System.arraycopy(points0, 0, pts, 0, n);
                    for (int[] g : games) pts[aWins(g[0], g[1], g[2], 0) ? g[0] : g[1]] += 1;
                    // Tiebreak at random, below any real difference in record.
                    for (int i = 0; i < n; i++) pts[i] += rnd.nextDouble() * 0.01;
                    seeds = new HashMap<>();
                    for (String c : confs) seeds.put(c, seedConference(c, pts, division, haveDivisions));
                }
                List<Integer> champs = new ArrayList<>();
                for (String c : confs) {
                    int[] s = seeds.get(c);
                    if (s != null) champs.add(playConference(s));
                }
                if (champs.size() == 2) {
                    int a = champs.get(0), b = champs.get(1);
                    count(aWins(a, b, 0, 4) ? a : b, 4);
                }
            }
            return tally;
        }

        /** Seeds 1 to 7 (index 0 unused): division winners first, then the best other records. Null if too few teams. */
        private int[] seedConference(String conf, double[] pts, String[] division, boolean haveDivisions) {
            List<Integer> members = new ArrayList<>();
            for (int i = 0; i < teams.size(); i++) if (teams.get(i).conference().equals(conf)) members.add(i);
            if (members.size() < 7) return null;
            Comparator<Integer> best = (a, b) -> Double.compare(pts[b], pts[a]);
            members.sort(best);
            List<Integer> winners = new ArrayList<>();
            if (haveDivisions) {
                Set<String> seen = new HashSet<>();
                for (int i : members) if (seen.add(division[i])) winners.add(i); // members are best-first
            }
            int[] s = new int[8];
            int k = 1;
            for (int i : winners) if (k <= 7) s[k++] = i;
            for (int i : members) {
                if (k > 7) break;
                if (!winners.contains(i)) s[k++] = i;
            }
            return s;
        }

        /** One conference's bracket from its seeds. Returns the conference champion. */
        private int playConference(int[] s) {
            for (int k = 1; k <= 7; k++) count(s[k], 0);
            if (byeCounts) count(s[1], 1);
            int[] alive = { 1, seedGame(s, 2, 7, 1), seedGame(s, 3, 6, 1), seedGame(s, 4, 5, 1) };
            for (int k = 1; k < 4; k++) count(s[alive[k]], 1);
            Arrays.sort(alive);
            int d1 = seedGame(s, alive[0], alive[3], 2), d2 = seedGame(s, alive[1], alive[2], 2);
            count(s[d1], 2);
            count(s[d2], 2);
            int champ = seedGame(s, Math.min(d1, d2), Math.max(d1, d2), 3);
            count(s[champ], 3);
            return s[champ];
        }

        /** A game between two seeds, the better (lower) seed at home. Returns the winning seed. */
        private int seedGame(int[] s, int hi, int lo, int round) {
            return aWins(s[hi], s[lo], 1, round) ? hi : lo;
        }

        // ---- College Football Playoff

        long[][] runCfb() {
            int n = teams.size();
            // Real seeds first; teams without one are seeded by rating after them.
            List<Integer> order = new ArrayList<>();
            for (int i = 0; i < n; i++) order.add(i);
            order.sort(Comparator.<Integer>comparingInt(i -> teams.get(i).seed() == null ? 99 : teams.get(i).seed())
                .thenComparing(i -> -base[i]));
            int[] s = new int[13];
            Arrays.fill(s, -1);
            for (int k = 0; k < Math.min(12, n); k++) s[k + 1] = order.get(k);

            for (int run = 0; run < t.sims(); run++) {
                jitter();
                for (int k = 1; k <= 12; k++) count(s[k], 0);
                if (byeCounts) for (int k = 1; k <= 4; k++) count(s[k], 1);
                // First round at the higher seed.
                int w512 = cfbGame(s, 5, 12, 1, true), w611 = cfbGame(s, 6, 11, 1, true);
                int w710 = cfbGame(s, 7, 10, 1, true), w89 = cfbGame(s, 8, 9, 1, true);
                for (int w : new int[] { w512, w611, w710, w89 }) count(s[w], 1);
                // Quarterfinals, semifinals and the final at neutral sites.
                int q1 = cfbGame(s, 1, w89, 2, false), q2 = cfbGame(s, 2, w710, 2, false);
                int q3 = cfbGame(s, 3, w611, 2, false), q4 = cfbGame(s, 4, w512, 2, false);
                for (int q : new int[] { q1, q2, q3, q4 }) count(s[q], 2);
                int f1 = cfbGame(s, q1, q4, 3, false), f2 = cfbGame(s, q2, q3, 3, false);
                count(s[f1], 3);
                count(s[f2], 3);
                count(s[cfbGame(s, f1, f2, 4, false)], 4);
            }
            return tally;
        }

        private int cfbGame(int[] s, int a, int b, int round, boolean higherSeedHosts) {
            int home = higherSeedHosts ? (a < b ? 1 : -1) : 0;
            return aWins(s[a], s[b], home, round) ? a : b;
        }
    }
}
