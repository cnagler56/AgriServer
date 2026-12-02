package com.home.playoffs;

/**
 * The two playoffs players can trade: the NFL playoffs and the College Football
 * Playoff. Both share one points balance per player.
 *
 * Teams are keyed by ESPN team id, but ESPN's college ids overlap its NFL ids
 * (team 2 is the Bills in one and Auburn in the other), so college teams are
 * stored at {@link #CFB_ID_OFFSET} + their ESPN id.
 *
 * The five payout levels line up across both:
 *   NFL: make playoffs, Wild Card, Divisional, Conference, Super Bowl
 *   CFP: make playoff,  First Round, Quarterfinal, Semifinal, Championship
 * The top 4 CFP seeds get a first-round bye, which counts like an NFL bye.
 */
public final class League {

    public static final String NFL = "NFL";
    public static final String CFB = "CFB";

    static final long CFB_ID_OFFSET = 10_000_000L;
    static final int NFL_FIELD_SIZE = 14;
    static final int CFB_FIELD_SIZE = 12;
    static final int CFB_BYES = 4;

    private League() {}

    static long cfbTeamId(long espnId) {
        return CFB_ID_OFFSET + espnId;
    }

    static long espnId(NflTeam t) {
        return League.CFB.equals(t.getLeague()) ? t.getId() - CFB_ID_OFFSET : t.getId();
    }

    static boolean isNfl(NflTeam t) {
        return NFL.equals(t.getLeague());
    }
}
