package com.home.playoffs;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Schedules, scores and playoff brackets for both leagues, from two free
 * sources that allow this kind of use:
 *
 *   NFL      nflverse (github.com/nflverse/nfldata), one CSV of every game with
 *            scores, updated shortly after games end. No key needed.
 *   College  CollegeFootballData.com, a free API that needs a key in the
 *            CFBD_API_KEY setting. Its free tier has a monthly call limit, so
 *            everything is cached (see the CACHE_* durations).
 *
 * Neither source has live in-game scores; games show as scheduled until final.
 *
 * Team ids stay ESPN's ids, as before: nflverse abbreviations are mapped to them
 * through {@link #NFL_TEAMS}, and CollegeFootballData already uses ESPN's ids.
 */
@Component
public class FootballData {

    private static final String NFLVERSE_GAMES = "https://raw.githubusercontent.com/nflverse/nfldata/master/data/games.csv";
    private static final String CFBD = "https://api.collegefootballdata.com";
    private static final ZoneId EASTERN = ZoneId.of("America/New_York");

    private static final Duration CACHE_NFL = Duration.ofMinutes(5);
    /** Regular-season college games only change on Saturdays; twice a day is plenty. */
    private static final Duration CACHE_CFB_REGULAR = Duration.ofHours(12);
    private static final Duration CACHE_CFB_POSTSEASON = Duration.ofHours(1);
    private static final Duration CACHE_CFB_FIELD = Duration.ofHours(2);
    private static final Duration CACHE_CFB_TEAMS = Duration.ofDays(7);
    private static final Duration CACHE_PAST_SEASON = Duration.ofDays(365);

    // ------------------------------------------------------------------ shapes the rest of the game uses

    public record StandingRow(long teamId, String abbreviation, String displayName, String shortName,
                              String conference, int wins, int losses, int ties, Integer seed) {}

    /** teamId is null for a slot not filled yet. seed is the playoff seed in playoff games, otherwise null. */
    public record Side(Long teamId, String abbreviation, String shortName, String displayName,
                       String score, boolean winner, Integer seed, String record) {}

    /**
     * state is "pre" or "post" (no live scores). detail is "Final" when finished.
     * headline names the playoff round or bowl, if any.
     */
    public record Game(String id, String date, String state, String detail, boolean completed, Side away, Side home,
                       String headline, boolean neutral, boolean postseason) {

        boolean bothTeamsKnown() { return away.teamId() != null && home.teamId() != null; }

        Side winner() {
            if (!completed) return null;
            if (away.winner()) return away;
            if (home.winner()) return home;
            return null;
        }

        Side loser() {
            Side w = winner();
            if (w == null) return null;
            return w == away ? home : away;
        }
    }

    /** seasonType 2 regular season, 3 playoffs. week is the playoff round in the playoffs (1, 2, 3, 5). */
    public record Scoreboard(int seasonYear, int seasonType, int week, List<Game> games) {}

    /** A College Football Playoff game. round: 1 First Round, 2 Quarterfinal, 3 Semifinal, 5 Championship. */
    public record CfpGame(int round, Game game) {}

    /** A team in the CFP field, with its seed and record. */
    public record CfpTeam(long espnId, String abbreviation, String displayName, String shortName, int seed, String record) {}

    /** An FBS team, for the commissioner's "add a CFP team" picker. espnId is the team's id (ESPN's numbering). */
    public record TeamInfo(long espnId, String abbreviation, String displayName, String shortName) {}

    // ------------------------------------------------------------------ NFL teams

    record NflTeamInfo(long id, String abbreviation, String displayName, String shortName, String conference, String division) {}

    /** All 32 teams with ESPN's ids. Keyed by nflverse's abbreviation (LA for the Rams, WAS for Washington). */
    static final Map<String, NflTeamInfo> NFL_TEAMS = new LinkedHashMap<>();

    static {
        Object[][] t = {
            { "BUF", 2L, "BUF", "Buffalo Bills", "Bills", "AFC", "EAST" },
            { "MIA", 15L, "MIA", "Miami Dolphins", "Dolphins", "AFC", "EAST" },
            { "NE", 17L, "NE", "New England Patriots", "Patriots", "AFC", "EAST" },
            { "NYJ", 20L, "NYJ", "New York Jets", "Jets", "AFC", "EAST" },
            { "BAL", 33L, "BAL", "Baltimore Ravens", "Ravens", "AFC", "NORTH" },
            { "CIN", 4L, "CIN", "Cincinnati Bengals", "Bengals", "AFC", "NORTH" },
            { "CLE", 5L, "CLE", "Cleveland Browns", "Browns", "AFC", "NORTH" },
            { "PIT", 23L, "PIT", "Pittsburgh Steelers", "Steelers", "AFC", "NORTH" },
            { "HOU", 34L, "HOU", "Houston Texans", "Texans", "AFC", "SOUTH" },
            { "IND", 11L, "IND", "Indianapolis Colts", "Colts", "AFC", "SOUTH" },
            { "JAX", 30L, "JAX", "Jacksonville Jaguars", "Jaguars", "AFC", "SOUTH" },
            { "TEN", 10L, "TEN", "Tennessee Titans", "Titans", "AFC", "SOUTH" },
            { "DEN", 7L, "DEN", "Denver Broncos", "Broncos", "AFC", "WEST" },
            { "KC", 12L, "KC", "Kansas City Chiefs", "Chiefs", "AFC", "WEST" },
            { "LV", 13L, "LV", "Las Vegas Raiders", "Raiders", "AFC", "WEST" },
            { "LAC", 24L, "LAC", "Los Angeles Chargers", "Chargers", "AFC", "WEST" },
            { "DAL", 6L, "DAL", "Dallas Cowboys", "Cowboys", "NFC", "EAST" },
            { "NYG", 19L, "NYG", "New York Giants", "Giants", "NFC", "EAST" },
            { "PHI", 21L, "PHI", "Philadelphia Eagles", "Eagles", "NFC", "EAST" },
            { "WAS", 28L, "WSH", "Washington Commanders", "Commanders", "NFC", "EAST" },
            { "CHI", 3L, "CHI", "Chicago Bears", "Bears", "NFC", "NORTH" },
            { "DET", 8L, "DET", "Detroit Lions", "Lions", "NFC", "NORTH" },
            { "GB", 9L, "GB", "Green Bay Packers", "Packers", "NFC", "NORTH" },
            { "MIN", 16L, "MIN", "Minnesota Vikings", "Vikings", "NFC", "NORTH" },
            { "ATL", 1L, "ATL", "Atlanta Falcons", "Falcons", "NFC", "SOUTH" },
            { "CAR", 29L, "CAR", "Carolina Panthers", "Panthers", "NFC", "SOUTH" },
            { "NO", 18L, "NO", "New Orleans Saints", "Saints", "NFC", "SOUTH" },
            { "TB", 27L, "TB", "Tampa Bay Buccaneers", "Buccaneers", "NFC", "SOUTH" },
            { "ARI", 22L, "ARI", "Arizona Cardinals", "Cardinals", "NFC", "WEST" },
            { "LA", 14L, "LAR", "Los Angeles Rams", "Rams", "NFC", "WEST" },
            { "SF", 25L, "SF", "San Francisco 49ers", "49ers", "NFC", "WEST" },
            { "SEA", 26L, "SEA", "Seattle Seahawks", "Seahawks", "NFC", "WEST" },
        };
        for (Object[] r : t) {
            NFL_TEAMS.put((String) r[0], new NflTeamInfo((Long) r[1], (String) r[2], (String) r[3], (String) r[4],
                (String) r[5], (String) r[5] + " " + r[6]));
        }
    }

    /** NFL team id to division, e.g. "AFC EAST". */
    public Map<Long, String> nflDivisions() {
        Map<Long, String> out = new HashMap<>();
        for (NflTeamInfo t : NFL_TEAMS.values()) out.put(t.id(), t.division());
        return out;
    }

    // ------------------------------------------------------------------ plumbing

    private final RestTemplate http;
    private final ObjectMapper json;
    private final String cfbdKey;
    private final Map<String, Cached<?>> cache = new ConcurrentHashMap<>();

    private record Cached<T>(T value, Instant until) {}

    public FootballData(ObjectMapper json, @Value("${CFBD_API_KEY:}") String cfbdKey) {
        SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(10_000);
        f.setReadTimeout(30_000);
        this.http = new RestTemplate(f);
        this.json = json;
        this.cfbdKey = cfbdKey == null ? "" : cfbdKey.trim();
    }

    /** Whether college data can be loaded (a CollegeFootballData key is set). */
    public boolean collegeAvailable() {
        return !cfbdKey.isEmpty();
    }

    @SuppressWarnings("unchecked")
    private <T> T cached(String key, Duration keep, Supplier<T> load) {
        Cached<?> c = cache.get(key);
        if (c != null && Instant.now().isBefore(c.until())) return (T) c.value();
        synchronized (this) {
            c = cache.get(key);
            if (c != null && Instant.now().isBefore(c.until())) return (T) c.value();
            T v = load.get();
            cache.put(key, new Cached<>(v, Instant.now().plus(keep)));
            return v;
        }
    }

    private String fetch(String url, HttpHeaders headers) {
        headers.set(HttpHeaders.USER_AGENT, "GridironExchange/1.0");
        return http.exchange(url, HttpMethod.GET, new HttpEntity<>(headers), String.class).getBody();
    }

    // ------------------------------------------------------------------ NFL (nflverse)

    /** One row of nflverse's games.csv, with team abbreviations mapped to our teams. */
    record NflRow(String id, int season, String type, int week, String gameday, String gametime,
                  NflTeamInfo away, Integer awayScore, NflTeamInfo home, Integer homeScore, boolean neutral, boolean overtime) {

        boolean completed() { return awayScore != null && homeScore != null; }

        boolean regular() { return "REG".equals(type); }

        /** Playoff round in our numbering: 1 Wild Card, 2 Divisional, 3 Conference, 5 Super Bowl; 0 regular season. */
        int round() {
            return switch (type) {
                case "WC" -> 1;
                case "DIV" -> 2;
                case "CON" -> 3;
                case "SB" -> 5;
                default -> 0;
            };
        }

        Instant kickoff() {
            LocalTime time = LocalTime.NOON;
            try {
                if (gametime != null && !gametime.isBlank()) time = LocalTime.parse(gametime.length() == 5 ? gametime : gametime.substring(0, 5));
            } catch (Exception ignored) { /* keep noon */ }
            return LocalDateTime.of(LocalDate.parse(gameday), time).atZone(EASTERN).toInstant();
        }
    }

    private List<NflRow> nflRows() {
        return cached("nfl-games", CACHE_NFL, () -> parseNfl(fetch(NFLVERSE_GAMES, new HttpHeaders())));
    }

    static List<NflRow> parseNfl(String csv) {
        if (csv == null || csv.isBlank()) throw new IllegalStateException("nflverse games file came back empty");
        String[] lines = csv.split("\r?\n");
        List<String> head = splitCsv(lines[0]);
        int id = head.indexOf("game_id"), season = head.indexOf("season"), type = head.indexOf("game_type"),
            week = head.indexOf("week"), day = head.indexOf("gameday"), time = head.indexOf("gametime"),
            away = head.indexOf("away_team"), awayScore = head.indexOf("away_score"), home = head.indexOf("home_team"),
            homeScore = head.indexOf("home_score"), location = head.indexOf("location"), ot = head.indexOf("overtime");
        if (id < 0 || season < 0 || home < 0 || homeScore < 0)
            throw new IllegalStateException("nflverse games file has unexpected columns");
        List<NflRow> out = new ArrayList<>();
        for (int i = 1; i < lines.length; i++) {
            if (lines[i].isBlank()) continue;
            List<String> f = splitCsv(lines[i]);
            if (f.size() <= Math.max(homeScore, location)) continue;
            NflTeamInfo a = NFL_TEAMS.get(f.get(away)), h = NFL_TEAMS.get(f.get(home));
            if (a == null || h == null) continue; // old franchise codes (OAK, SD, STL)
            out.add(new NflRow(f.get(id), Integer.parseInt(f.get(season)), f.get(type), Integer.parseInt(f.get(week)),
                f.get(day), time >= 0 ? f.get(time) : "", a, intOrNull(f.get(awayScore)), h, intOrNull(f.get(homeScore)),
                "Neutral".equalsIgnoreCase(f.get(location)), ot >= 0 && "1".equals(f.get(ot))));
        }
        return out;
    }

    static List<String> splitCsv(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quoted) {
                if (c == '"' && i + 1 < line.length() && line.charAt(i + 1) == '"') { cur.append('"'); i++; }
                else if (c == '"') quoted = false;
                else cur.append(c);
            } else if (c == '"') {
                quoted = true;
            } else if (c == ',') {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        out.add(cur.toString());
        return out;
    }

    private static Integer intOrNull(String s) {
        if (s == null || s.isBlank() || "NA".equals(s)) return null;
        try {
            return (int) Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private List<NflRow> nflSeason(int season) {
        return nflRows().stream().filter(r -> r.season() == season).toList();
    }

    /** Win-loss-tie and tiebreak numbers for one NFL team, from finished regular-season games. */
    private static final class Rec {
        final NflTeamInfo team;
        int w, l, t, pointsFor, pointsAgainst, divW, divG, confW, confG;
        double divT, confT;

        Rec(NflTeamInfo team) { this.team = team; }

        int games() { return w + l + t; }
        double pct() { return games() == 0 ? 0 : (w + 0.5 * t) / games(); }
        double divPct() { return divG == 0 ? 0 : (divW + 0.5 * divT) / divG; }
        double confPct() { return confG == 0 ? 0 : (confW + 0.5 * confT) / confG; }
        String record() { return t > 0 ? w + "-" + l + "-" + t : w + "-" + l; }
    }

    private static Map<Long, Rec> records(List<NflRow> season) {
        Map<Long, Rec> out = new LinkedHashMap<>();
        for (NflTeamInfo t : NFL_TEAMS.values()) out.put(t.id(), new Rec(t));
        for (NflRow g : season) {
            if (!g.regular() || !g.completed()) continue;
            Rec h = out.get(g.home().id()), a = out.get(g.away().id());
            int m = g.homeScore() - g.awayScore();
            boolean div = g.home().division().equals(g.away().division());
            boolean conf = g.home().conference().equals(g.away().conference());
            add(h, m, g.homeScore(), g.awayScore(), div, conf);
            add(a, -m, g.awayScore(), g.homeScore(), div, conf);
        }
        return out;
    }

    private static void add(Rec r, int margin, int pf, int pa, boolean div, boolean conf) {
        if (margin > 0) r.w++; else if (margin < 0) r.l++; else r.t++;
        r.pointsFor += pf;
        r.pointsAgainst += pa;
        double res = margin > 0 ? 1 : margin == 0 ? 0.5 : 0;
        if (div) { r.divG++; if (res == 1) r.divW++; else if (res == 0.5) r.divT++; }
        if (conf) { r.confG++; if (res == 1) r.confW++; else if (res == 0.5) r.confT++; }
    }

    /**
     * Order teams best first, NFL style but simplified: record, then head-to-head
     * among teams with the same record, then (division ties only) division record
     * and record in common games, then conference record, then point differential.
     */
    private static List<Rec> rank(List<Rec> teams, List<NflRow> season, boolean sameDivision) {
        Map<Long, Double> h2h = new HashMap<>();
        Map<Long, Double> common = new HashMap<>();
        Map<Double, List<Rec>> byPct = new HashMap<>();
        for (Rec r : teams) byPct.computeIfAbsent(r.pct(), k -> new ArrayList<>()).add(r);
        for (List<Rec> tied : byPct.values()) {
            Set<Long> ids = new HashSet<>();
            for (Rec r : tied) ids.add(r.team.id());
            Map<Long, double[]> wl = new HashMap<>();
            for (NflRow g : season) {
                if (!g.regular() || !g.completed()) continue;
                long h = g.home().id(), a = g.away().id();
                if (tied.size() < 2 || !ids.contains(h) || !ids.contains(a)) continue;
                int m = g.homeScore() - g.awayScore();
                wl.computeIfAbsent(h, k -> new double[2])[0] += m > 0 ? 1 : m == 0 ? 0.5 : 0;
                wl.computeIfAbsent(h, k -> new double[2])[1]++;
                wl.computeIfAbsent(a, k -> new double[2])[0] += m < 0 ? 1 : m == 0 ? 0.5 : 0;
                wl.computeIfAbsent(a, k -> new double[2])[1]++;
            }
            // Outside a division, a 3+ team tie only uses head-to-head when a team beat
            // (or lost to) every other tied team.
            boolean sweepOnly = !sameDivision && tied.size() > 2;
            for (Rec r : tied) {
                double[] x = wl.get(r.team.id());
                double v = x == null || x[1] == 0 ? 0.5 : x[0] / x[1];
                if (sweepOnly) {
                    boolean playedAll = playedEach(r.team.id(), ids, season);
                    v = playedAll && v == 1 ? 1 : playedAll && v == 0 ? 0 : 0.5;
                }
                h2h.put(r.team.id(), v);
            }
            // Record against opponents every tied team has played.
            Set<Long> shared = null;
            for (Rec r : tied) {
                Set<Long> opp = new HashSet<>();
                for (NflRow g : season) {
                    if (!g.regular() || !g.completed()) continue;
                    if (g.home().id() == r.team.id()) opp.add(g.away().id());
                    else if (g.away().id() == r.team.id()) opp.add(g.home().id());
                }
                if (shared == null) shared = opp; else shared.retainAll(opp);
            }
            for (Rec r : tied) {
                double w = 0, n = 0;
                for (NflRow g : season) {
                    if (!g.regular() || !g.completed() || shared == null) continue;
                    boolean home = g.home().id() == r.team.id(), away = g.away().id() == r.team.id();
                    if (!home && !away) continue;
                    if (!shared.contains(home ? g.away().id() : g.home().id())) continue;
                    int m = (g.homeScore() - g.awayScore()) * (home ? 1 : -1);
                    w += m > 0 ? 1 : m == 0 ? 0.5 : 0;
                    n++;
                }
                common.put(r.team.id(), n == 0 ? 0.5 : w / n);
            }
        }
        List<Rec> out = new ArrayList<>(teams);
        Comparator<Rec> c = Comparator.<Rec>comparingDouble(Rec::pct).reversed()
            .thenComparing(Comparator.<Rec>comparingDouble(r -> h2h.get(r.team.id())).reversed());
        if (sameDivision) {
            c = c.thenComparing(Comparator.<Rec>comparingDouble(Rec::divPct).reversed())
                .thenComparing(Comparator.<Rec>comparingDouble(r -> common.get(r.team.id())).reversed());
        }
        c = c.thenComparing(Comparator.<Rec>comparingDouble(Rec::confPct).reversed())
            .thenComparing(Comparator.<Rec>comparingInt(r -> r.pointsFor - r.pointsAgainst).reversed())
            .thenComparing(r -> r.team.abbreviation());
        out.sort(c);
        return out;
    }

    private static boolean playedEach(long team, Set<Long> group, List<NflRow> season) {
        Set<Long> met = new HashSet<>();
        for (NflRow g : season) {
            if (!g.regular() || !g.completed()) continue;
            if (g.home().id() == team) met.add(g.away().id());
            else if (g.away().id() == team) met.add(g.home().id());
        }
        for (long o : group) if (o != team && !met.contains(o)) return false;
        return true;
    }

    /**
     * Seeds per conference, by team id: 1 to 7 are the playoff seeds, 8 to 16
     * rank the teams outside the field. Once the Wild Card games are
     * scheduled the field and its pairings are taken from them (hosts are seeds
     * 2 to 4, the team without a game is seed 1); before that it's a projection
     * from current records. Empty before any games are played.
     */
    private static Map<Long, Integer> seeds(List<NflRow> season, Map<Long, Rec> recs) {
        Map<Long, Integer> out = new HashMap<>();
        if (recs.values().stream().allMatch(r -> r.games() == 0)) return out;
        List<NflRow> wildCard = season.stream().filter(g -> g.round() == 1).toList();
        for (String conf : List.of("AFC", "NFC")) {
            List<Rec> members = recs.values().stream().filter(r -> r.team.conference().equals(conf)).toList();
            List<NflRow> wc = wildCard.stream().filter(g -> g.home().conference().equals(conf)).toList();
            if (wc.size() == 3) {
                Set<Long> inWc = new HashSet<>();
                List<Rec> hosts = new ArrayList<>();
                for (NflRow g : wc) {
                    inWc.add(g.home().id());
                    inWc.add(g.away().id());
                    hosts.add(recs.get(g.home().id()));
                }
                hosts = rank(hosts, season, false);
                for (int k = 0; k < 3; k++) {
                    long host = hosts.get(k).team.id();
                    out.put(host, k + 2);
                    for (NflRow g : wc) if (g.home().id() == host) out.put(g.away().id(), 7 - k);
                }
                List<Rec> others = rank(members.stream().filter(r -> !inWc.contains(r.team.id())).toList(), season, false);
                // The best team without a Wild Card game has the bye; the rest are ranked 8 and down.
                for (int k = 0; k < others.size(); k++) out.put(others.get(k).team.id(), k == 0 ? 1 : 7 + k);
                continue;
            }
            Map<String, List<Rec>> byDiv = new HashMap<>();
            for (Rec r : members) byDiv.computeIfAbsent(r.team.division(), k -> new ArrayList<>()).add(r);
            List<Rec> winners = new ArrayList<>();
            for (List<Rec> div : byDiv.values()) winners.add(rank(div, season, true).get(0));
            winners = rank(winners, season, false);
            Set<Long> winnerIds = new HashSet<>();
            for (int k = 0; k < winners.size(); k++) {
                out.put(winners.get(k).team.id(), k + 1);
                winnerIds.add(winners.get(k).team.id());
            }
            List<Rec> rest = rank(members.stream().filter(r -> !winnerIds.contains(r.team.id())).toList(), season, false);
            // Wild cards are 5 to 7; everyone else keeps going (8 and down) so the standings stay in order.
            for (int k = 0; k < rest.size(); k++) out.put(rest.get(k).team.id(), 5 + k);
        }
        return out;
    }

    public List<StandingRow> standings(int season) {
        List<NflRow> rows = nflSeason(season);
        Map<Long, Rec> recs = records(rows);
        Map<Long, Integer> seeds = seeds(rows, recs);
        List<StandingRow> out = new ArrayList<>();
        for (Rec r : recs.values()) {
            NflTeamInfo t = r.team;
            out.add(new StandingRow(t.id(), t.abbreviation(), t.displayName(), t.shortName(), t.conference(),
                r.w, r.l, r.t, seeds.get(t.id())));
        }
        return out;
    }

    private static Game nflGame(NflRow g, Map<Long, Rec> recs, Map<Long, Integer> seeds) {
        boolean done = g.completed();
        boolean post = !g.regular();
        Side away = nflSide(g.away(), g.awayScore(), done && g.awayScore() > g.homeScore(), recs, post ? seeds : Map.of());
        Side home = nflSide(g.home(), g.homeScore(), done && g.homeScore() > g.awayScore(), recs, post ? seeds : Map.of());
        String headline = switch (g.round()) {
            case 1 -> "Wild Card Round";
            case 2 -> "Divisional Round";
            case 3 -> "Conference Championship";
            case 5 -> "Super Bowl";
            default -> "";
        };
        return new Game(g.id(), g.kickoff().toString(), done ? "post" : "pre",
            done ? (g.overtime() ? "Final/OT" : "Final") : "Scheduled", done, away, home, headline, g.neutral(), post);
    }

    private static Side nflSide(NflTeamInfo t, Integer score, boolean winner, Map<Long, Rec> recs, Map<Long, Integer> seeds) {
        Rec r = recs.get(t.id());
        return new Side(t.id(), t.abbreviation(), t.shortName(), t.displayName(), score == null ? "" : String.valueOf(score),
            winner, seeds.get(t.id()), r == null ? "" : r.record());
    }

    /** One playoff round's NFL games: week 1 Wild Card, 2 Divisional, 3 Conference, 5 Super Bowl. */
    public Scoreboard postseasonWeek(int season, int week) {
        List<NflRow> rows = nflSeason(season);
        Map<Long, Rec> recs = records(rows);
        Map<Long, Integer> seeds = seeds(rows, recs);
        List<Game> games = rows.stream().filter(g -> g.round() == week).map(g -> nflGame(g, recs, seeds)).toList();
        return new Scoreboard(season, 3, week, games);
    }

    /** Every game of a season, oldest first, regular season and playoffs. */
    public List<Game> seasonGames(String league, int season) {
        if (League.CFB.equals(league)) {
            List<Game> out = new ArrayList<>(cfbGames(season, false));
            out.addAll(cfbGames(season, true));
            out.sort(Comparator.comparing(Game::date).thenComparing(Game::id));
            return out;
        }
        List<NflRow> rows = nflSeason(season);
        Map<Long, Rec> recs = records(rows);
        Map<Long, Integer> seeds = seeds(rows, recs);
        return rows.stream().sorted(Comparator.comparing(NflRow::kickoff).thenComparing(NflRow::id))
            .map(g -> nflGame(g, recs, seeds)).toList();
    }

    /** This week's games for a league: the first week with games still to play, or the last week once all are done. */
    public Scoreboard currentScoreboard(String league) {
        if (League.CFB.equals(league)) return currentCfb();
        List<NflRow> all = nflRows();
        int season = all.stream().mapToInt(NflRow::season).max().orElseThrow();
        List<NflRow> rows = nflSeason(season);
        Map<Long, Rec> recs = records(rows);
        Map<Long, Integer> seeds = seeds(rows, recs);
        Map<Integer, List<NflRow>> byWeek = new java.util.TreeMap<>();
        for (NflRow r : rows) byWeek.computeIfAbsent(r.week(), k -> new ArrayList<>()).add(r);
        Integer pick = null, last = null;
        Instant soon = Instant.now().plus(Duration.ofDays(3));
        for (Map.Entry<Integer, List<NflRow>> e : byWeek.entrySet()) {
            boolean open = e.getValue().stream().anyMatch(g -> !g.completed());
            if (open) {
                Instant first = e.getValue().stream().map(NflRow::kickoff).min(Comparator.naturalOrder()).orElseThrow();
                // Early in the week, keep showing last week's finals until the next games are close.
                pick = first.isAfter(soon) && last != null ? last : e.getKey();
                break;
            }
            last = e.getKey();
        }
        if (pick == null) pick = last;
        if (pick == null) return new Scoreboard(season, 2, 0, List.of());
        List<NflRow> week = byWeek.get(pick);
        NflRow any = week.get(0);
        List<Game> games = week.stream().sorted(Comparator.comparing(NflRow::kickoff)).map(g -> nflGame(g, recs, seeds)).toList();
        return any.regular() ? new Scoreboard(season, 2, any.week(), games) : new Scoreboard(season, 3, any.round(), games);
    }

    // ------------------------------------------------------------------ College (CollegeFootballData)

    private JsonNode cfbd(String path) {
        if (cfbdKey.isEmpty()) throw new IllegalStateException("college data needs a CollegeFootballData key (CFBD_API_KEY)");
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(cfbdKey);
        h.set(HttpHeaders.ACCEPT, "application/json");
        try {
            String body = fetch(CFBD + path, h);
            return json.readTree(body == null ? "[]" : body);
        } catch (HttpClientErrorException.NotFound e) {
            return json.createArrayNode();
        } catch (HttpClientErrorException e) {
            throw new IllegalStateException("CollegeFootballData said " + e.getStatusCode().value()
                + (e.getStatusCode().value() == 401 ? " (check CFBD_API_KEY)" : e.getStatusCode().value() == 429 ? " (monthly call limit reached)" : ""));
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Couldn't read CollegeFootballData's answer", e);
        }
    }

    private Duration cfbKeep(int season, Duration current) {
        return season < currentCfbSeason() ? CACHE_PAST_SEASON : current;
    }

    /** The college season that's on now: a season's bowls run into January. */
    private static int currentCfbSeason() {
        LocalDate d = LocalDate.now(EASTERN);
        return d.getMonthValue() <= 7 ? d.getYear() - 1 : d.getYear();
    }

    private List<Game> cfbGames(int season, boolean postseason) {
        String type = postseason ? "postseason" : "regular";
        return cached("cfb-games-" + season + "-" + type,
            cfbKeep(season, postseason ? CACHE_CFB_POSTSEASON : CACHE_CFB_REGULAR),
            () -> parseCfbGames(cfbd("/games?year=" + season + "&seasonType=" + type + "&classification=fbs"), postseason));
    }

    private List<Game> parseCfbGames(JsonNode arr, boolean postseason) {
        Map<Long, TeamInfo> info = new HashMap<>();
        try {
            for (TeamInfo t : fbsTeams()) info.put(t.espnId(), t);
        } catch (Exception ignored) { /* fall back to the school names in the games */ }
        List<Game> out = new ArrayList<>();
        for (JsonNode g : arr) {
            boolean done = g.path("completed").asBoolean(false);
            JsonNode p = g.path("playoff");
            boolean cfp = p.isObject() && "cfp".equals(p.path("competition").asText(""));
            Integer hs = g.path("homePoints").isNumber() ? g.path("homePoints").asInt() : null;
            Integer as = g.path("awayPoints").isNumber() ? g.path("awayPoints").asInt() : null;
            Side home = cfbSide(g, "home", hs, as, done, cfp ? p.path("homeSeed") : null, info);
            Side away = cfbSide(g, "away", as, hs, done, cfp ? p.path("awaySeed") : null, info);
            String headline = cfp ? "College Football Playoff " + p.path("roundName").asText("")
                + (p.path("bowlName").isTextual() ? " at the " + p.path("bowlName").asText() : "")
                : g.path("notes").asText("");
            out.add(new Game(g.path("id").asText(), g.path("startDate").asText(""), done ? "post" : "pre",
                done ? "Final" : "Scheduled", done, away, home, headline.trim(), g.path("neutralSite").asBoolean(false), postseason));
        }
        return out;
    }

    private static Side cfbSide(JsonNode g, String side, Integer pts, Integer other, boolean done, JsonNode seed,
                                Map<Long, TeamInfo> info) {
        long id = g.path(side + "Id").asLong(-1);
        String school = g.path(side + "Team").asText("");
        TeamInfo t = info.get(id);
        boolean winner = done && pts != null && other != null && pts > other;
        Integer s = seed != null && seed.isNumber() ? seed.asInt() : null;
        return new Side(id > 0 ? id : null, t != null ? t.abbreviation() : abbreviate(school),
            t != null ? t.shortName() : school, t != null ? t.displayName() : school,
            pts == null ? "" : String.valueOf(pts), winner, s, "");
    }

    private static String abbreviate(String school) {
        String letters = school.replaceAll("[^A-Za-z ]", "");
        String[] words = letters.trim().split("\\s+");
        if (words.length > 1) {
            StringBuilder b = new StringBuilder();
            for (String w : words) if (!w.isEmpty()) b.append(Character.toUpperCase(w.charAt(0)));
            return b.toString();
        }
        return letters.length() <= 4 ? letters.toUpperCase() : letters.substring(0, 4).toUpperCase();
    }

    /** The season's College Football Playoff games (First Round through the Championship). */
    public List<CfpGame> cfpGames(int season) {
        List<CfpGame> out = new ArrayList<>();
        for (Game g : cfbGames(season, true)) {
            String h = g.headline().toLowerCase();
            if (!h.startsWith("college football playoff")) continue;
            int round = h.contains("first round") ? 1
                : h.contains("quarterfinal") ? 2
                : h.contains("semifinal") ? 3
                : h.contains("championship") ? 5 : 0;
            if (round > 0) out.add(new CfpGame(round, g));
        }
        return out;
    }

    /** The 12-team CFP field with seeds, or empty before the bracket is announced. */
    public List<CfpTeam> cfpField(int season) {
        return cached("cfb-field-" + season, cfbKeep(season, CACHE_CFB_FIELD), () -> {
            Map<Long, TeamInfo> info = new HashMap<>();
            for (TeamInfo t : fbsTeams()) info.put(t.espnId(), t);
            Map<Long, int[]> wl = new HashMap<>();
            for (Game g : cfbGames(season, false)) countRecord(g, wl);
            for (Game g : cfbGames(season, true)) if (!g.headline().toLowerCase().startsWith("college football playoff")) countRecord(g, wl);
            List<CfpTeam> out = new ArrayList<>();
            for (JsonNode p : cfbd("/playoffs/cfp/participants?year=" + season)) {
                long id = p.path("team").path("id").asLong(-1);
                int seed = p.path("seed").asInt(0);
                if (id <= 0 || seed <= 0) continue;
                String school = p.path("team").path("school").asText("");
                TeamInfo t = info.getOrDefault(id, new TeamInfo(id, abbreviate(school), school, school));
                int[] r = wl.getOrDefault(id, new int[2]);
                out.add(new CfpTeam(id, t.abbreviation(), t.displayName(), t.shortName(), seed, r[0] + "-" + r[1]));
            }
            return out;
        });
    }

    private static void countRecord(Game g, Map<Long, int[]> wl) {
        if (!g.completed()) return;
        Side w = g.winner(), l = g.loser();
        if (w == null || l == null || w.teamId() == null || l.teamId() == null) return;
        wl.computeIfAbsent(w.teamId(), k -> new int[2])[0]++;
        wl.computeIfAbsent(l.teamId(), k -> new int[2])[1]++;
    }

    /** Every FBS team. */
    public List<TeamInfo> fbsTeams() {
        int season = currentCfbSeason();
        return cached("cfb-teams-" + season, CACHE_CFB_TEAMS, () -> {
            List<TeamInfo> out = new ArrayList<>();
            for (JsonNode t : cfbd("/teams/fbs?year=" + season)) {
                String school = t.path("school").asText("");
                String mascot = t.path("mascot").asText("");
                String abbr = t.path("abbreviation").asText("");
                out.add(new TeamInfo(t.path("id").asLong(), abbr.isBlank() ? abbreviate(school) : abbr,
                    mascot.isBlank() ? school : school + " " + mascot, school));
            }
            return out;
        });
    }

    /** College games around today: this week's, or the bowls and CFP once the regular season is over. */
    private Scoreboard currentCfb() {
        int season = currentCfbSeason();
        List<Game> regular = cfbGames(season, false);
        boolean regularDone = !regular.isEmpty() && regular.stream().allMatch(Game::completed);
        if (regularDone) {
            List<Game> post = cfbGames(season, true).stream()
                .sorted(Comparator.comparing(Game::date)).toList();
            return new Scoreboard(season, 3, 0, post);
        }
        Instant now = Instant.now();
        Instant from = now.minus(Duration.ofDays(4)), to = now.plus(Duration.ofDays(4));
        List<Game> near = regular.stream().filter(g -> {
            try {
                Instant d = Instant.parse(g.date());
                return d.isAfter(from) && d.isBefore(to);
            } catch (Exception e) {
                return false;
            }
        }).sorted(Comparator.comparing(Game::date)).toList();
        return new Scoreboard(season, 2, 0, near);
    }
}
