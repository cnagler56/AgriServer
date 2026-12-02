package com.home.playoffs;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
    /** ESPN's core API: the betting futures shown on espn.com/nfl/futures. */
    private static final String CORE = "https://sports.core.api.espn.com/v2/sports/football/leagues/nfl";
    private static final Pattern TEAM_REF = Pattern.compile("/teams/(\\d+)");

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

    /** teamId is null for a slot ESPN hasn't filled yet ("TBD"). */
    public record Side(Long teamId, String abbreviation, String shortName, String score, boolean winner) {}

    /** state is "pre", "in" or "post". detail is ESPN's short status, e.g. "Final" or "Q3 5:21". */
    public record Game(String id, String date, String state, String detail, boolean completed, Side away, Side home) {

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

    /**
     * One futures market, e.g. "NFL - Super Bowl Winner" (type "winLeague"), the
     * two conference winner markets (type "winConference"), or "NFL - To Make the
     * Playoffs" (no type). odds maps ESPN team id to American odds (+400, -150).
     */
    public record FuturesMarket(String name, String type, String provider, Map<Long, Integer> odds) {}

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

    /** Every NFL futures market ESPN lists for the season, using the first sportsbook in each. */
    public List<FuturesMarket> futures(int season) {
        JsonNode root = get(CORE + "/seasons/" + season + "/futures?limit=100");
        List<FuturesMarket> markets = new ArrayList<>();
        for (JsonNode item : root.path("items")) {
            JsonNode book = item.path("futures").path(0);
            Map<Long, Integer> odds = new LinkedHashMap<>();
            for (JsonNode entry : book.path("books")) {
                Matcher m = TEAM_REF.matcher(entry.path("team").path("$ref").asText(""));
                Integer american = parseAmerican(entry.path("value").asText(""));
                if (m.find() && american != null) odds.put(Long.parseLong(m.group(1)), american);
            }
            markets.add(new FuturesMarket(item.path("name").asText(""), item.path("type").asText(""),
                book.path("provider").path("name").asText(""), odds));
        }
        return markets;
    }

    /** "+400" -> 400, "-150" -> -150, "EVEN" -> 100; anything else -> null. */
    static Integer parseAmerican(String v) {
        String s = v.trim();
        if (s.equalsIgnoreCase("EVEN") || s.equalsIgnoreCase("EV")) return 100;
        try {
            int n = Integer.parseInt(s.startsWith("+") ? s.substring(1) : s);
            return Math.abs(n) >= 100 ? n : null;
        } catch (NumberFormatException e) {
            return null;
        }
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
                Side side = new Side(id > 0 ? id : null, team.path("abbreviation").asText(),
                    team.path("shortDisplayName").asText(team.path("abbreviation").asText()),
                    c.path("score").asText(""), c.path("winner").asBoolean(false));
                if ("home".equals(c.path("homeAway").asText())) home = side; else away = side;
            }
            if (home == null || away == null) continue;
            games.add(new Game(ev.path("id").asText(), ev.path("date").asText(), type.path("state").asText(),
                type.path("shortDetail").asText(), type.path("completed").asBoolean(false), away, home));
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
