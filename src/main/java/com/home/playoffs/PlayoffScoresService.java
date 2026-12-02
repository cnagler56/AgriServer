package com.home.playoffs;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.springframework.stereotype.Service;

import com.home.playoffs.EspnClient.Game;
import com.home.playoffs.EspnClient.Scoreboard;

/**
 * This week's NFL games and scores from ESPN, cached for a minute so a room
 * full of players refreshing doesn't hit ESPN once each.
 */
@Service
public class PlayoffScoresService {

    private static final Duration CACHE_FOR = Duration.ofSeconds(60);

    private final EspnClient espn;
    private ScoresView cached;
    private Instant cachedAt = Instant.EPOCH;

    public PlayoffScoresService(EspnClient espn) {
        this.espn = espn;
    }

    public record TeamScore(String abbreviation, String name, String score, boolean winner) {}

    /** state is "pre", "in" or "post"; detail is ESPN's short status, e.g. "Final" or "Q3 5:21". */
    public record GameView(String id, String date, String state, String detail, TeamScore away, TeamScore home) {}

    public record ScoresView(String label, List<GameView> games) {}

    public synchronized ScoresView current() {
        if (cached != null && Instant.now().isBefore(cachedAt.plus(CACHE_FOR))) return cached;
        Scoreboard sb;
        try {
            sb = espn.currentScoreboard();
        } catch (Exception e) {
            if (cached != null) return cached;
            throw PlayoffException.badRequest("Couldn't load scores from ESPN right now.");
        }
        List<GameView> games = sb.games().stream().map(PlayoffScoresService::view).toList();
        cached = new ScoresView(label(sb), games);
        cachedAt = Instant.now();
        return cached;
    }

    private static GameView view(Game g) {
        return new GameView(g.id(), g.date(), g.state(), g.detail(),
            new TeamScore(g.away().abbreviation(), g.away().shortName(), g.away().score(), g.away().winner()),
            new TeamScore(g.home().abbreviation(), g.home().shortName(), g.home().score(), g.home().winner()));
    }

    private static String label(Scoreboard sb) {
        if (sb.seasonType() == 3) {
            return switch (sb.week()) {
                case 1 -> "Wild Card Round";
                case 2 -> "Divisional Round";
                case 3 -> "Conference Championships";
                case 4 -> "Pro Bowl";
                case 5 -> "Super Bowl";
                default -> "Playoffs";
            };
        }
        if (sb.seasonType() == 1) return "Preseason Week " + sb.week();
        return "Week " + sb.week();
    }
}
