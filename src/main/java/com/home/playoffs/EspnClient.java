package com.home.playoffs;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Reads NFL data from ESPN's public site API (the JSON feeds behind espn.com).
 * These feeds are unofficial and undocumented, so they could change without
 * notice. The commissioner page can set results by hand if that happens.
 *
 * Postseason "weeks": 1 Wild Card, 2 Divisional, 3 Conference, 4 Pro Bowl, 5 Super Bowl.
 */
@Component
public class EspnClient {

    private static final String SITE = "https://site.api.espn.com/apis/site/v2/sports/football/nfl";
    private static final String STANDINGS = "https://site.api.espn.com/apis/v2/sports/football/nfl/standings";
    private static final String CFB_SITE = "https://site.api.espn.com/apis/site/v2/sports/football/college-football";
    /** ESPN's group id for FBS (the top division, which plays in the CFP). */
    private static final int FBS = 80;

    private final RestTemplate http;
    private final ObjectMapper json;

    public EspnClient(ObjectMapper json) {
        SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(5_000);
        f.setReadTimeout(15_000);
        this.http = new RestTemplate(f);
        this.json = json;
    }

    public record StandingRow(long teamId, String abbreviation, String displayName, String shortName,
                              String conference, int wins, int losses, int ties, Integer seed) {}

    /**
     * teamId is null for a slot ESPN hasn't filled yet ("TBD"). seed is ESPN's
     * ranking shown next to the team (the CFP seed in playoff games), or null.
     */
    public record Side(Long teamId, String abbreviation, String shortName, String displayName,
                       String score, boolean winner, Integer seed, String record) {}

    /** state is "pre", "in" or "post". detail is ESPN's short status, e.g. "Final" or "Q3 5:21". */
    /** headline is ESPN's note on the game, e.g. "College Football Playoff Quarterfinal at the Rose Bowl". */
    public record Game(String id, String date, String state, String detail, boolean completed, Side away, Side home,
                       String headline, boolean neutral) {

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

    public record Scoreboard(int seasonYear, int seasonType, int week, List<Game> games) {}

    /** A College Football Playoff game. round uses the NFL week numbers: 1 First Round, 2 Quarterfinal, 3 Semifinal, 5 Championship. */
    public record CfpGame(int round, Game game) {}

    /** An FBS team, for the commissioner's "add a CFP team" picker. */
    public record TeamInfo(long espnId, String abbreviation, String displayName, String shortName) {}

    public List<StandingRow> standings(int season) {
        JsonNode root = get(STANDINGS + "?season=" + season);
        List<StandingRow> rows = new ArrayList<>();
        for (JsonNode conf : root.path("children")) {
            String conference = conf.path("abbreviation").asText();
            for (JsonNode e : conf.path("standings").path("entries")) {
                JsonNode team = e.path("team");
                int wins = 0, losses = 0, ties = 0;
                Integer seed = null;
                for (JsonNode st : e.path("stats")) {
                    switch (st.path("name").asText()) {
                        case "wins" -> wins = st.path("value").asInt();
                        case "losses" -> losses = st.path("value").asInt();
                        case "ties" -> ties = st.path("value").asInt();
                        case "playoffSeed" -> {
                            int v = st.path("value").asInt(0);
                            seed = v > 0 ? v : null;
                        }
                        default -> { }
                    }
                }
                rows.add(new StandingRow(team.path("id").asLong(), team.path("abbreviation").asText(),
                    team.path("displayName").asText(), team.path("shortDisplayName").asText(),
                    conference, wins, losses, ties, seed));
            }
        }
        if (rows.isEmpty()) throw new IllegalStateException("ESPN standings came back empty for season " + season);
        return rows;
    }

    public Scoreboard postseasonWeek(int season, int week) {
        return scoreboard(SITE + "/scoreboard?seasontype=3&week=" + week + "&dates=" + season);
    }

    /** Whatever week ESPN considers current (regular season or playoffs). */
    public Scoreboard currentScoreboard() {
        return scoreboard(SITE + "/scoreboard");
    }

    /** Whatever week ESPN considers current for a league ("NFL" or "CFB"). College shows FBS games. */
    public Scoreboard currentScoreboard(String league) {
        return League.CFB.equals(league) ? scoreboard(CFB_SITE + "/scoreboard?groups=" + FBS) : currentScoreboard();
    }

    /**
     * The season's College Football Playoff games (First Round through the
     * Championship), picked out of the bowl season by ESPN's game notes.
     * Before the bracket is set these come back with TBD teams or not at all.
     */
    public List<CfpGame> cfpGames(int season) {
        Scoreboard sb = scoreboard(CFB_SITE + "/scoreboard?seasontype=3&groups=" + FBS + "&limit=200&dates=" + season);
        if (sb.seasonYear() != 0 && sb.seasonYear() != season) return List.of();
        List<CfpGame> out = new ArrayList<>();
        for (Game g : sb.games()) {
            String h = g.headline() == null ? "" : g.headline().toLowerCase();
            if (!h.contains("college football playoff")) continue;
            int round = h.contains("first round") ? 1
                : h.contains("quarterfinal") ? 2
                : h.contains("semifinal") ? 3
                : h.contains("national championship") ? 5 : 0;
            if (round > 0) out.add(new CfpGame(round, g));
        }
        return out;
    }

    /**
     * One week's games for a league: seasonType 2 is the regular season, 3 the
     * postseason. Week 0 means the whole season type (used for college bowl
     * season). College is limited to FBS games, which include FBS teams' games
     * against FCS opponents.
     */
    public Scoreboard weekGames(String league, int season, int seasonType, int week) {
        String w = week > 0 ? "&week=" + week : "";
        if (League.CFB.equals(league)) {
            return scoreboard(CFB_SITE + "/scoreboard?seasontype=" + seasonType + w
                + "&dates=" + season + "&groups=" + FBS + "&limit=400");
        }
        return scoreboard(SITE + "/scoreboard?seasontype=" + seasonType + w + "&dates=" + season);
    }

    /** NFL team id to its division, e.g. "AFC EAST". */
    public Map<Long, String> nflDivisions(int season) {
        JsonNode root = get(STANDINGS + "?season=" + season + "&level=3");
        Map<Long, String> out = new java.util.HashMap<>();
        for (JsonNode conf : root.path("children")) {
            String c = conf.path("abbreviation").asText();
            for (JsonNode div : conf.path("children")) {
                String name = c + " " + div.path("abbreviation").asText(div.path("name").asText());
                for (JsonNode e : div.path("standings").path("entries")) {
                    out.put(e.path("team").path("id").asLong(), name);
                }
            }
        }
        return out;
    }

    /** Every college team ESPN lists (about 760, all divisions), so any CFP team can be found. */
    public List<TeamInfo> fbsTeams() {
        // ESPN ignores the FBS filter here and caps the list at the limit, so ask for all of them.
        JsonNode root = get(CFB_SITE + "/teams?limit=1000");
        List<TeamInfo> out = new ArrayList<>();
        for (JsonNode t : root.path("sports").path(0).path("leagues").path(0).path("teams")) {
            JsonNode team = t.path("team");
            out.add(new TeamInfo(team.path("id").asLong(), team.path("abbreviation").asText(),
                team.path("displayName").asText(), team.path("shortDisplayName").asText()));
        }
        return out;
    }

    private Scoreboard scoreboard(String url) {
        JsonNode root = get(url);
        List<Game> games = new ArrayList<>();
        for (JsonNode ev : root.path("events")) {
            JsonNode comp = ev.path("competitions").path(0);
            JsonNode type = comp.path("status").path("type");
            Side home = null, away = null;
            for (JsonNode c : comp.path("competitors")) {
                JsonNode team = c.path("team");
                long id = team.path("id").asLong(-1);
                int rank = c.path("curatedRank").path("current").asInt(99);
                Side side = new Side(id > 0 ? id : null, team.path("abbreviation").asText(),
                    team.path("shortDisplayName").asText(team.path("abbreviation").asText()),
                    team.path("displayName").asText(""),
                    c.path("score").asText(""), c.path("winner").asBoolean(false),
                    rank > 0 && rank < 99 ? rank : null,
                    c.path("records").path(0).path("summary").asText(""));
                if ("home".equals(c.path("homeAway").asText())) home = side; else away = side;
            }
            if (home == null || away == null) continue;
            games.add(new Game(ev.path("id").asText(), ev.path("date").asText(), type.path("state").asText(),
                type.path("shortDetail").asText(), type.path("completed").asBoolean(false), away, home,
                comp.path("notes").path(0).path("headline").asText(""), comp.path("neutralSite").asBoolean(false)));
        }
        return new Scoreboard(root.path("season").path("year").asInt(0), root.path("season").path("type").asInt(0),
            root.path("week").path("number").asInt(0), games);
    }

    private JsonNode get(String url) {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.USER_AGENT, "Mozilla/5.0");
        headers.set(HttpHeaders.ACCEPT, "application/json");
        String body = http.exchange(url, HttpMethod.GET, new HttpEntity<>(headers), String.class).getBody();
        try {
            return json.readTree(body == null ? "{}" : body);
        } catch (Exception e) {
            throw new IllegalStateException("Couldn't read ESPN response from " + url, e);
        }
    }
}
