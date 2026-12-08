package com.home.playoffs;

import java.time.Instant;
import java.util.List;

/** JSON shapes the playoffs API sends to the browser. */
public final class PlayoffViews {

    private PlayoffViews() {}

    public record RulesView(
        long startingPoints,
        long payoutPlayoffs,
        long payoutWildCard,
        long payoutDivisional,
        long payoutConference,
        long payoutSuperBowl,
        long maxValue,
        boolean byeCountsAsWin,
        boolean tradingOpen,
        int season,
        boolean fieldSet,
        Instant lastSyncAt,
        String lastSyncMessage) {}

    /**
     * points: the player's balance, including proceeds from short sales.
     * reservedForShorts: points held back to cover the most current shorts could cost.
     * heldForOrders: points held back in case open orders trade.
     * available: what's left to place new orders with.
     * estimatedValue: points plus every position valued at its current price.
     */
    public record AccountView(
        long points,
        long reservedForShorts,
        long heldForOrders,
        long available,
        long estimatedValue) {}

    /**
     * status: REGULAR_SEASON, IN_PLAYOFFS, ELIMINATED, MISSED_PLAYOFFS or CHAMPION.
     * earned: points per share locked in so far. maxPossible: the most it can still pay.
     * expectedValue: what a share is worth on average going by our power-rating model, and
     * chance*: the chance of earning each level (0 to 1). All null until the model has loaded.
     */
    public record TeamRow(
        long id,
        String abbreviation,
        String name,
        String shortName,
        String conference,
        String record,
        Integer seed,
        String status,
        boolean madePlayoffs,
        boolean wonWildCard,
        boolean wonDivisional,
        boolean wonConference,
        boolean wonSuperBowl,
        long earned,
        long maxPossible,
        Long bestBid,
        Long bestBidQuantity,
        Long bestAsk,
        Long bestAskQuantity,
        Long lastPrice,
        long mark,
        long myPosition,
        Long settledValue,
        Long expectedValue,
        Double chancePlayoffs,
        Double chanceWildCard,
        Double chanceDivisional,
        Double chanceConference,
        Double chanceSuperBowl,
        /* Shares of the viewer's own orders at the best bid / best offer. */
        long myBestBidQuantity,
        long myBestAskQuantity,
        /* "NFL" or "CFB". */
        String league) {}

    /** Where expected values come from. Both null until the model has loaded. */
    public record OddsInfo(String source, Instant updatedAt) {}

    public record MarketView(RulesView rules, AccountView account, OddsInfo odds, List<TeamRow> teams) {}

    public record BookLevel(long price, long quantity, int orders) {}

    public record TradeView(long price, long quantity, Instant time) {}

    /** instrument: "S" for shares or an option code such as "C4000"; instrumentLabel: "Shares", "4000 Call". */
    public record OrderView(
        long id,
        long teamId,
        String teamAbbreviation,
        String teamName,
        String instrument,
        String instrumentLabel,
        String side,
        long price,
        long quantity,
        long remaining,
        String status,
        Instant createdAt) {}

    /**
     * One option on one team. type: CALL or PUT. low/high: the least and most one
     * contract can still pay. fairValue: what it's worth on average by our model
     * (null until the model has loaded). cap: the most it could ever pay.
     */
    public record OptionQuote(
        String instrument,
        String label,
        String type,
        long strike,
        Long bestBid,
        Long bestBidQuantity,
        Long bestAsk,
        Long bestAskQuantity,
        Long lastPrice,
        Long fairValue,
        long low,
        long high,
        long cap,
        long myPosition,
        long myBestBidQuantity,
        long myBestAskQuantity) {}

    /** One strike of a team's option chain: its call and its put. */
    public record OptionRow(long strike, OptionQuote call, OptionQuote put) {}

    /**
     * bids, asks and recentTrades are for {@code instrument} (shares unless the
     * page asked for an option); myOrders covers the team's shares and options.
     */
    public record TeamView(
        TeamRow team,
        RulesView rules,
        AccountView account,
        OddsInfo odds,
        String instrument,
        String instrumentLabel,
        List<BookLevel> bids,
        List<BookLevel> asks,
        List<TradeView> recentTrades,
        List<OrderView> myOrders,
        List<OptionRow> options) {}

    /**
     * value = quantity x mark: what the position is worth at the current price (negative for shorts).
     * team.myPosition is the player's shares in that team, whatever this position is in.
     */
    public record PositionView(TeamRow team, String instrument, String instrumentLabel,
                               long quantity, long mark, long value,
                               /* Per unit: our model's fair value (null until loaded), and the least and most it can still pay. */
                               Long fairValue, long low, long high,
                               /* Per unit: the average price paid (long) or received (short) for what's held now. Null if unknown. */
                               Long avgPrice) {}

    public record SettlementView(
        String teamAbbreviation,
        String teamName,
        String instrumentLabel,
        long quantity,
        long valuePerShare,
        long amount,
        Instant time) {}

    public record PortfolioView(
        AccountView account,
        List<PositionView> positions,
        List<OrderView> openOrders,
        List<SettlementView> settlements) {}

    /** A player's portfolio, for the commissioner. */
    public record PlayerPortfolioView(long playerId, String displayName, PortfolioView portfolio) {}

    public record LeaderRow(int rank, long playerId, String displayName, long estimatedValue, long points, boolean you) {}

    public record Fill(long price, long quantity) {}

    /** Result of placing an order: what traded right away, and what's left resting in the book. */
    public record PlaceResult(long orderId, String status, long remaining, List<Fill> fills) {}

    /** Result of posting a quote. A side that wasn't part of the quote is null. */
    public record QuoteResult(PlaceResult bid, PlaceResult offer) {}

    public record AdminView(RulesView rules, List<TeamRow> teams, HouseView house, PlayersView players) {}

    /** How many player accounts there are (not counting the House), and the commissioner's limit. */
    public record PlayersView(long count, long maxPlayers) {}

    /**
     * A player's open order, for the commissioner. fairValue: what one unit is
     * worth by our model (null until it has loaded), to judge whether the House
     * gets a good price by trading against it.
     */
    public record AdminOrderView(
        long orderId,
        long playerId,
        String playerName,
        String playerEmail,
        long teamId,
        String teamAbbreviation,
        String teamName,
        String league,
        String instrument,
        String instrumentLabel,
        String side,
        long price,
        long quantity,
        long remaining,
        Instant createdAt,
        Long fairValue) {}

    /**
     * Every player's open orders, plus the House's points so the commissioner can
     * see what it can afford. housePoints/houseAvailable are null until the House has first run.
     */
    public record AdminOrdersView(Long housePoints, Long houseAvailable, List<AdminOrderView> orders) {}

    /** Result of the House trading against one order. */
    public record AdminFillResult(String message, AdminOrdersView orders) {}

    /**
     * The House (automatic market maker) settings and how it's doing, for the
     * commissioner. points/estimatedValue are null until it has first run.
     */
    public record HouseView(
        boolean enabled,
        long spreadPercent,
        long minShares,
        long maxShares,
        long maxPosition,
        long bankroll,
        Long points,
        Long estimatedValue,
        int openQuotes,
        int teamsHeld) {}
}
