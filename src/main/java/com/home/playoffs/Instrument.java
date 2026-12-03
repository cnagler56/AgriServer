package com.home.playoffs;

import java.util.ArrayList;
import java.util.List;

/**
 * What an order, trade or position is in: a team's shares, or a call or put
 * option on those shares at a strike price.
 *
 * Stored as a short code: "S" for shares, "C4000" for the 4,000 call, "P2000"
 * for the 2,000 put. Options pay out when the team's shares do:
 *   - a call pays max(value - strike, 0) per contract
 *   - a put pays max(strike - value, 0) per contract
 * so the most a call can pay is (max share value - strike) and the most a put
 * can pay is the strike. Those caps play the part the max share value plays for
 * shares in the points checks.
 */
public record Instrument(Kind kind, long strike) {

    public enum Kind { SHARES, CALL, PUT }

    public static final String SHARES_CODE = "S";
    public static final Instrument SHARES = new Instrument(Kind.SHARES, 0);

    /** Strikes offered on every team. */
    static final long STRIKE_STEP = 1000;
    static final long STRIKE_MIN = 1000;
    static final long STRIKE_MAX = 9000;

    /** Parse a code; null or blank means shares. Throws a bad request for anything else unrecognized. */
    public static Instrument parse(String code) {
        if (code == null || code.isBlank() || SHARES_CODE.equalsIgnoreCase(code.trim())) return SHARES;
        String c = code.trim().toUpperCase();
        Kind kind = switch (c.charAt(0)) {
            case 'C' -> Kind.CALL;
            case 'P' -> Kind.PUT;
            default -> throw PlayoffException.badRequest("Unknown contract: " + code);
        };
        long strike;
        try {
            strike = Long.parseLong(c.substring(1));
        } catch (NumberFormatException e) {
            throw PlayoffException.badRequest("Unknown contract: " + code);
        }
        if (strike < STRIKE_MIN || strike > STRIKE_MAX || strike % STRIKE_STEP != 0)
            throw PlayoffException.badRequest("Strikes run from " + STRIKE_MIN + " to " + STRIKE_MAX
                + " in steps of " + STRIKE_STEP + ".");
        return new Instrument(kind, strike);
    }

    public static Instrument call(long strike) { return new Instrument(Kind.CALL, strike); }
    public static Instrument put(long strike) { return new Instrument(Kind.PUT, strike); }

    /** Every strike offered, lowest first, that is below the most a share can pay. */
    public static List<Long> strikes(long maxValue) {
        List<Long> out = new ArrayList<>();
        for (long k = STRIKE_MIN; k <= STRIKE_MAX && k < maxValue; k += STRIKE_STEP) out.add(k);
        return out;
    }

    public boolean isShares() { return kind == Kind.SHARES; }
    public boolean isOption() { return kind != Kind.SHARES; }

    public String code() {
        return switch (kind) {
            case SHARES -> SHARES_CODE;
            case CALL -> "C" + strike;
            case PUT -> "P" + strike;
        };
    }

    /** "Shares", "4000 Call", "2000 Put". */
    public String label() {
        return switch (kind) {
            case SHARES -> "Shares";
            case CALL -> strike + " Call";
            case PUT -> strike + " Put";
        };
    }

    /** "share"/"shares" or "contract"/"contracts", for messages. */
    public String unit(long n) {
        String u = isShares() ? "share" : "contract";
        return n == 1 ? u : u + "s";
    }

    /** The most one unit can ever pay, given the most a share can pay. */
    public long cap(long maxValue) {
        return switch (kind) {
            case SHARES -> maxValue;
            case CALL -> Math.max(0, maxValue - strike);
            case PUT -> strike;
        };
    }

    /** What one unit pays when the team's shares pay {@code value}. */
    public long payoff(long value) {
        return switch (kind) {
            case SHARES -> value;
            case CALL -> Math.max(0, value - strike);
            case PUT -> Math.max(0, strike - value);
        };
    }

    /**
     * The least and most one unit can still pay, given the least (earned so far)
     * and most a share of the team can still pay.
     */
    public long[] range(long shareLo, long shareHi) {
        long a = payoff(shareLo), b = payoff(shareHi);
        return new long[] { Math.min(a, b), Math.max(a, b) };
    }

    /**
     * Expected payoff of one unit, from the chances of reaching each payout level
     * (each chance already includes the later ones, so reaching exactly level k
     * has chance c[k] - c[k+1]) and the points each level adds.
     */
    public double fairValue(double[] chances, long[] pay) {
        double ev = 0;
        long cumulative = 0;
        // Ending with nothing: chance 1 - c[0].
        ev += Math.max(0, 1.0 - chances[0]) * payoff(0);
        for (int lv = 0; lv < chances.length; lv++) {
            cumulative += pay[lv];
            double next = lv + 1 < chances.length ? chances[lv + 1] : 0.0;
            double exactly = Math.max(0, chances[lv] - next);
            ev += exactly * payoff(cumulative);
        }
        return ev;
    }
}
