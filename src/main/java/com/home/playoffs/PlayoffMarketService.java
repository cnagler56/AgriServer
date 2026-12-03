package com.home.playoffs;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.home.playoffs.PlayoffOrder.Side;
import com.home.playoffs.PlayoffOrder.Status;
import com.home.playoffs.PlayoffViews.AccountView;
import com.home.playoffs.PlayoffViews.BookLevel;
import com.home.playoffs.PlayoffViews.Fill;
import com.home.playoffs.PlayoffViews.LeaderRow;
import com.home.playoffs.PlayoffViews.MarketView;
import com.home.playoffs.PlayoffViews.OrderView;
import com.home.playoffs.PlayoffViews.PlaceResult;
import com.home.playoffs.PlayoffViews.PortfolioView;
import com.home.playoffs.PlayoffViews.PositionView;
import com.home.playoffs.PlayoffViews.QuoteResult;
import com.home.playoffs.PlayoffViews.RulesView;
import com.home.playoffs.PlayoffViews.SettlementView;
import com.home.playoffs.PlayoffViews.TeamRow;
import com.home.playoffs.PlayoffViews.TeamView;
import com.home.playoffs.PlayoffViews.TradeView;

/**
 * The trading engine: limit orders, matching, points checks and payouts.
 *
 * Matching: an incoming order trades against the best-priced resting orders on
 * the other side (earliest first at the same price), at the resting order's
 * price. Whatever doesn't trade rests in the book until filled or cancelled.
 *
 * Points checks: nobody can ever owe more than they have. With M = the most a
 * share can pay (a champion's total), a player must always keep free
 *   - M per share they are short (the worst case at payout), plus
 *   - price x shares for each open bid, plus
 *   - (M - price) x shares for each open offer that would go short.
 * Offers covered by shares the player already holds need nothing.
 *
 * Every change runs under one lock and one transaction ({@link #locked}). This
 * assumes a single backend instance, which is how AgriServer runs on Railway.
 */
@Service
public class PlayoffMarketService {

    static final long MAX_ORDER_QUANTITY = 1_000_000;
    private static final int BOOK_DEPTH = 15;

    private static final Comparator<PlayoffOrder> TIME_PRIORITY =
        Comparator.comparing(PlayoffOrder::getCreatedAt).thenComparing(PlayoffOrder::getId);
    /** Cheapest offers first. */
    private static final Comparator<PlayoffOrder> ASKS =
        Comparator.comparingLong(PlayoffOrder::getPrice).thenComparing(TIME_PRIORITY);
    /** Highest bids first. */
    private static final Comparator<PlayoffOrder> BIDS =
        Comparator.comparingLong(PlayoffOrder::getPrice).reversed().thenComparing(TIME_PRIORITY);

    private final ReentrantLock lock = new ReentrantLock(true);
    private final TransactionTemplate tx;
    private final TransactionTemplate readTx;
    private final PlayoffSettingsService settings;
    private final NflTeamRepository teams;
    private final PlayoffAccountRepository accounts;
    private final PlayoffPositionRepository positions;
    private final PlayoffOrderRepository orders;
    private final PlayoffTradeRepository trades;
    private final PlayoffSettlementRepository settlements;
    private final PlayoffUserRepository users;
    private final PlayoffOddsService oddsService;

    public PlayoffMarketService(PlatformTransactionManager txManager, PlayoffSettingsService settings,
                                NflTeamRepository teams, PlayoffAccountRepository accounts,
                                PlayoffPositionRepository positions, PlayoffOrderRepository orders,
                                PlayoffTradeRepository trades, PlayoffSettlementRepository settlements,
                                PlayoffUserRepository users, PlayoffOddsService oddsService) {
        this.oddsService = oddsService;
        this.tx = new TransactionTemplate(txManager);
        this.readTx = new TransactionTemplate(txManager);
        this.readTx.setReadOnly(true);
        this.settings = settings;
        this.teams = teams;
        this.accounts = accounts;
        this.positions = positions;
        this.orders = orders;
        this.trades = trades;
        this.settlements = settlements;
        this.users = users;
    }

    /** Whether anyone has ever ordered, traded or held this team. */
    boolean hasActivity(Long teamId) {
        return orders.existsByTeamId(teamId) || trades.existsByTeamId(teamId) || !positions.findByTeamId(teamId).isEmpty();
    }

    /** Run a change to the market while holding the market lock, in one transaction. */
    public <T> T locked(Supplier<T> work) {
        lock.lock();
        try {
            return tx.execute(status -> work.get());
        } finally {
            lock.unlock();
        }
    }

    // ── Orders ───────────────────────────────────────────────────────────

    /**
     * Place one order. With immediateOnly, whatever can't trade right away is
     * cancelled instead of resting in the book (used to take a price off the board).
     */
    public PlaceResult placeOrder(Long playerId, Long teamId, Side side, Long price, Long quantity, boolean immediateOnly) {
        if (teamId == null) throw PlayoffException.badRequest("Choose a team.");
        if (side == null) throw PlayoffException.badRequest("Choose buy or sell.");
        if (price == null || quantity == null) throw PlayoffException.badRequest("Enter a price and a number of shares.");
        return locked(() -> placeInLock(playerId, teamId, side, price, quantity, immediateOnly));
    }

    /**
     * Post a bid, an offer, or both at once (making a market). Both sides go in
     * one transaction: if either is rejected, neither is placed. The bid is
     * placed first, so the offer's points check already counts it.
     */
    public QuoteResult placeQuote(Long playerId, Long teamId, Long bidPrice, Long bidQuantity,
                                  Long offerPrice, Long offerQuantity) {
        if (teamId == null) throw PlayoffException.badRequest("Choose a team.");
        boolean hasBid = bidPrice != null || bidQuantity != null;
        boolean hasOffer = offerPrice != null || offerQuantity != null;
        if (!hasBid && !hasOffer) throw PlayoffException.badRequest("Enter a bid, an offer, or both.");
        if (hasBid && (bidPrice == null || bidQuantity == null))
            throw PlayoffException.badRequest("Enter both a price and a number of shares for your bid.");
        if (hasOffer && (offerPrice == null || offerQuantity == null))
            throw PlayoffException.badRequest("Enter both a price and a number of shares for your offer.");
        if (hasBid && hasOffer && bidPrice >= offerPrice)
            throw PlayoffException.badRequest("Your bid has to be lower than your offer.");

        return locked(() -> new QuoteResult(
            hasBid ? placeInLock(playerId, teamId, Side.BUY, bidPrice, bidQuantity, false) : null,
            hasOffer ? placeInLock(playerId, teamId, Side.SELL, offerPrice, offerQuantity, false) : null));
    }

    /** Validate, check points, save and match one order. Must run inside {@link #locked}. */
    PlaceResult placeInLock(Long playerId, Long teamId, Side side, long price, long quantity,
                                    boolean immediateOnly) {
        PlayoffSettings s = settings.get();
        if (!Boolean.TRUE.equals(s.getTradingOpen()))
            throw PlayoffException.badRequest("Trading is closed right now.");
        NflTeam team = teams.findById(teamId)
            .orElseThrow(() -> PlayoffException.notFound("No such team."));
        if (team.isSettled())
            throw PlayoffException.badRequest("Trading in the " + team.getShortName()
                + " has ended. Each share paid " + team.getSettledValue() + " points.");
        long max = settings.maxValue(s);
        String what = side == Side.BUY ? "Bid" : "Offer";
        if (price < 1 || price > max)
            throw PlayoffException.badRequest(what + " price must be between 1 and " + max + ".");
        if (quantity < 1 || quantity > MAX_ORDER_QUANTITY)
            throw PlayoffException.badRequest(what + " shares must be between 1 and " + MAX_ORDER_QUANTITY + ".");

        for (PlayoffOrder mine : orders.findByPlayerIdAndTeamIdAndStatus(playerId, teamId, Status.OPEN)) {
            if (mine.getSide() != side && crosses(side, price, mine.getPrice())) {
                throw PlayoffException.badRequest("Your " + what.toLowerCase() + " at " + price
                    + " would trade with your own " + (side == Side.BUY ? "offer" : "bid") + " at "
                    + mine.getPrice() + ". Cancel that one first or change your price.");
            }
        }

        PlayoffAccount account = accountForUpdate(playerId, s);
        LocalDateTime now = LocalDateTime.now();
        PlayoffOrder order = new PlayoffOrder();
        order.setPlayerId(playerId);
        order.setTeamId(teamId);
        order.setSide(side);
        order.setPrice(price);
        order.setQuantity(quantity);
        order.setRemaining(quantity);
        order.setStatus(Status.OPEN);
        order.setCreatedAt(now);
        order.setUpdatedAt(now);

        long shortfall = committed(playerId, max, order) - account.getCash();
        if (shortfall > 0) {
            throw PlayoffException.badRequest("Not enough points. Your " + what.toLowerCase() + " needs "
                + shortfall + " more points than you have available.");
        }
        order = orders.save(order);

        Set<Long> counterparties = new LinkedHashSet<>();
        List<Fill> fills = match(order, s, counterparties);
        if (immediateOnly && order.getRemaining() > 0) {
            order.setStatus(Status.CANCELLED);
            order.setUpdatedAt(LocalDateTime.now());
            order = orders.save(order);
        }

        // Safety net: the checks above should make this impossible. If it ever
        // trips, the whole request rolls back rather than leaving anyone owing points.
        counterparties.add(playerId);
        for (Long id : counterparties) {
            if (committed(id, max, null) > cashOf(id, s)) {
                throw new IllegalStateException("Playoffs points check failed for player " + id);
            }
        }
        return new PlaceResult(order.getId(), order.getStatus().name(), order.getRemaining(), fills);
    }

    public void cancelOrder(Long playerId, Long orderId) {
        locked(() -> {
            PlayoffOrder o = orders.findById(orderId)
                .filter(x -> x.getPlayerId().equals(playerId))
                .orElseThrow(() -> PlayoffException.notFound("No such order."));
            if (o.getStatus() != Status.OPEN)
                throw PlayoffException.badRequest("That order is no longer open.");
            o.setStatus(Status.CANCELLED);
            o.setUpdatedAt(LocalDateTime.now());
            orders.save(o);
            return null;
        });
    }

    private static boolean crosses(Side incoming, long incomingPrice, long restingPrice) {
        return incoming == Side.BUY ? incomingPrice >= restingPrice : incomingPrice <= restingPrice;
    }

    private List<Fill> match(PlayoffOrder incoming, PlayoffSettings s, Set<Long> counterparties) {
        boolean buying = incoming.getSide() == Side.BUY;
        List<PlayoffOrder> book = orders.findByTeamIdAndStatus(incoming.getTeamId(), Status.OPEN).stream()
            .filter(o -> o.getSide() != incoming.getSide())
            .filter(o -> !o.getPlayerId().equals(incoming.getPlayerId()))
            .sorted(buying ? ASKS : BIDS)
            .toList();

        List<Fill> fills = new ArrayList<>();
        LocalDateTime now = LocalDateTime.now();
        for (PlayoffOrder resting : book) {
            if (incoming.getRemaining() == 0) break;
            if (!crosses(incoming.getSide(), incoming.getPrice(), resting.getPrice())) break;

            long qty = Math.min(incoming.getRemaining(), resting.getRemaining());
            long price = resting.getPrice();
            Long buyer = buying ? incoming.getPlayerId() : resting.getPlayerId();
            Long seller = buying ? resting.getPlayerId() : incoming.getPlayerId();

            moveShares(buyer, seller, incoming.getTeamId(), price, qty, s);
            reduce(resting, qty, now);
            reduce(incoming, qty, now);

            PlayoffTrade t = new PlayoffTrade();
            t.setTeamId(incoming.getTeamId());
            t.setBuyerId(buyer);
            t.setSellerId(seller);
            t.setPrice(price);
            t.setQuantity(qty);
            t.setCreatedAt(now);
            trades.save(t);

            counterparties.add(resting.getPlayerId());
            fills.add(new Fill(price, qty));
        }
        orders.save(incoming);
        return fills;
    }

    private void reduce(PlayoffOrder o, long qty, LocalDateTime now) {
        o.setRemaining(o.getRemaining() - qty);
        if (o.getRemaining() == 0) o.setStatus(Status.FILLED);
        o.setUpdatedAt(now);
        orders.save(o);
    }

    private void moveShares(Long buyerId, Long sellerId, Long teamId, long price, long qty, PlayoffSettings s) {
        PlayoffAccount buyer = accountForUpdate(buyerId, s);
        PlayoffAccount seller = accountForUpdate(sellerId, s);
        buyer.setCash(buyer.getCash() - price * qty);
        seller.setCash(seller.getCash() + price * qty);
        accounts.save(buyer);
        accounts.save(seller);
        adjustPosition(buyerId, teamId, qty);
        adjustPosition(sellerId, teamId, -qty);
    }

    private void adjustPosition(Long playerId, Long teamId, long delta) {
        PlayoffPosition p = positions.findByPlayerIdAndTeamId(playerId, teamId).orElseGet(() -> {
            PlayoffPosition fresh = new PlayoffPosition();
            fresh.setPlayerId(playerId);
            fresh.setTeamId(teamId);
            fresh.setQuantity(0L);
            return fresh;
        });
        p.setQuantity(p.getQuantity() + delta);
        if (p.getQuantity() == 0) {
            if (p.getId() != null) positions.delete(p);
        } else {
            positions.save(p);
        }
    }

    // ── Points checks ────────────────────────────────────────────────────

    private record Commitments(long reservedForShorts, long heldForOrders) {
        long total() { return reservedForShorts + heldForOrders; }
    }

    /** Points the player must keep free, optionally counting an order not yet saved. */
    private long committed(Long playerId, long max, PlayoffOrder extra) {
        return commitments(playerId, max, extra).total();
    }

    private Commitments commitments(Long playerId, long max, PlayoffOrder extra) {
        Map<Long, Long> held = new HashMap<>();
        for (PlayoffPosition p : positions.findByPlayerId(playerId)) held.put(p.getTeamId(), p.getQuantity());

        List<PlayoffOrder> open = new ArrayList<>(orders.findByPlayerIdAndStatus(playerId, Status.OPEN));
        if (extra != null) open.add(extra);

        long reserved = 0;
        for (long q : held.values()) if (q < 0) reserved += max * -q;

        long forOrders = 0;
        Map<Long, List<PlayoffOrder>> byTeam = open.stream().collect(Collectors.groupingBy(PlayoffOrder::getTeamId));
        for (Map.Entry<Long, List<PlayoffOrder>> e : byTeam.entrySet()) {
            long covered = Math.max(0, held.getOrDefault(e.getKey(), 0L));
            List<PlayoffOrder> sells = new ArrayList<>();
            for (PlayoffOrder o : e.getValue()) {
                if (o.getSide() == Side.BUY) forOrders += o.getPrice() * o.getRemaining();
                else sells.add(o);
            }
            // Shares already held cover the highest offers first, which leaves the
            // costliest (lowest-priced) offers counted as shorts: the cautious choice.
            sells.sort(Comparator.comparingLong(PlayoffOrder::getPrice).reversed());
            for (PlayoffOrder o : sells) {
                long c = Math.min(covered, o.getRemaining());
                covered -= c;
                forOrders += (max - o.getPrice()) * (o.getRemaining() - c);
            }
        }
        return new Commitments(reserved, forOrders);
    }

    private PlayoffAccount accountForUpdate(Long playerId, PlayoffSettings s) {
        return accounts.findById(playerId).orElseGet(() -> {
            PlayoffAccount a = new PlayoffAccount();
            a.setPlayerId(playerId);
            a.setCash(s.getStartingPoints());
            return accounts.save(a);
        });
    }

    /** A player who hasn't traded yet has no account row; they count as holding the starting points. */
    private long cashOf(Long playerId, PlayoffSettings s) {
        return accounts.findById(playerId).map(PlayoffAccount::getCash).orElse(s.getStartingPoints());
    }

    /** Cancel all of a player's open orders on one team. Must run inside {@link #locked}. */
    void cancelOpenInLock(Long playerId, Long teamId) {
        LocalDateTime now = LocalDateTime.now();
        for (PlayoffOrder o : orders.findByPlayerIdAndTeamIdAndStatus(playerId, teamId, Status.OPEN)) {
            o.setStatus(Status.CANCELLED);
            o.setUpdatedAt(now);
            orders.save(o);
        }
    }

    // ── Payouts ──────────────────────────────────────────────────────────

    /**
     * Pay out every position in a team at {@code value} points per share, cancel
     * its open orders, and close its market. Must be called inside {@link #locked}.
     */
    void settleInLock(NflTeam team, long value, PlayoffSettings s) {
        LocalDateTime now = LocalDateTime.now();
        for (PlayoffOrder o : orders.findByTeamIdAndStatus(team.getId(), Status.OPEN)) {
            o.setStatus(Status.CANCELLED);
            o.setUpdatedAt(now);
            orders.save(o);
        }
        for (PlayoffPosition p : positions.findByTeamId(team.getId())) {
            long amount = p.getQuantity() * value;
            PlayoffAccount a = accountForUpdate(p.getPlayerId(), s);
            a.setCash(a.getCash() + amount);
            accounts.save(a);

            PlayoffSettlement rec = new PlayoffSettlement();
            rec.setPlayerId(p.getPlayerId());
            rec.setTeamId(team.getId());
            rec.setQuantity(p.getQuantity());
            rec.setValuePerShare(value);
            rec.setAmount(amount);
            rec.setCreatedAt(now);
            settlements.save(rec);

            positions.delete(p);
        }
        team.setSettledValue(value);
        team.setSettledAt(now);
        team.setUpdatedAt(now);
        teams.save(team);
    }

    // ── Views ────────────────────────────────────────────────────────────

    /** Everything a view needs about the whole market, loaded once. */
    private final class Snapshot {
        final PlayoffSettings s;
        final long max;
        final List<NflTeam> teamList;
        final Map<Long, NflTeam> teamsById;
        final Map<Long, List<PlayoffOrder>> openByTeam;
        final Map<Long, Long> lastPrice;
        final Map<Long, Long> marks = new HashMap<>();
        /** Expected values from the betting odds; empty if none are loaded. */
        final Map<Long, PlayoffOddsService.TeamOdds> odds;
        /** The player looking, so rows can say which best prices are their own. Null on the commissioner page. */
        Long viewer;

        Snapshot(PlayoffSettings s) {
            this.s = s;
            this.max = settings.maxValue(s);
            this.teamList = teams.findAll().stream().sorted(TEAM_ORDER).toList();
            this.odds = oddsService.compute(teamList, s);
            this.teamsById = teamList.stream().collect(Collectors.toMap(NflTeam::getId, t -> t));
            this.openByTeam = orders.findByStatus(Status.OPEN).stream()
                .collect(Collectors.groupingBy(PlayoffOrder::getTeamId));
            this.lastPrice = trades.findLatestPerTeam().stream()
                .collect(Collectors.toMap(PlayoffTrade::getTeamId, PlayoffTrade::getPrice, (a, b) -> b));
            for (NflTeam t : teamList) marks.put(t.getId(), markFor(t));
        }

        Long best(Long teamId, Side side) {
            return openByTeam.getOrDefault(teamId, List.of()).stream()
                .filter(o -> o.getSide() == side)
                .map(PlayoffOrder::getPrice)
                .reduce((a, b) -> side == Side.BUY ? Math.max(a, b) : Math.min(a, b))
                .orElse(null);
        }

        Long quantityAt(Long teamId, Side side, Long price) {
            if (price == null) return null;
            return openByTeam.getOrDefault(teamId, List.of()).stream()
                .filter(o -> o.getSide() == side && o.getPrice() == price)
                .mapToLong(PlayoffOrder::getRemaining).sum();
        }

        /**
         * Current value of one share for estimates: the last trade, else the midpoint
         * of the best bid and offer, else what's already earned; always kept between
         * what's earned and the most the team can still pay.
         */
        private long markFor(NflTeam t) {
            if (t.isSettled()) return t.getSettledValue();
            long lo = settings.earned(t, s);
            long hi = Math.max(lo, settings.maxPossible(t, s));
            Long last = lastPrice.get(t.getId());
            long m;
            if (last != null) {
                m = last;
            } else {
                Long bid = best(t.getId(), Side.BUY);
                Long ask = best(t.getId(), Side.SELL);
                m = (bid != null && ask != null) ? (bid + ask) / 2 : lo;
            }
            return Math.max(lo, Math.min(hi, m));
        }

        /** Shares of the viewer's own orders at this price. */
        long mineAt(Long teamId, Side side, Long price) {
            if (price == null || viewer == null) return 0;
            return openByTeam.getOrDefault(teamId, List.of()).stream()
                .filter(o -> o.getSide() == side && o.getPrice() == price && o.getPlayerId().equals(viewer))
                .mapToLong(PlayoffOrder::getRemaining).sum();
        }

        TeamRow row(NflTeam t, long myPosition) {
            Long bid = best(t.getId(), Side.BUY);
            Long ask = best(t.getId(), Side.SELL);
            PlayoffOddsService.TeamOdds o = odds.get(t.getId());
            double[] c = o == null ? null : o.chances();
            return new TeamRow(
                t.getId(), t.getAbbreviation(), t.getDisplayName(), t.getShortName(), t.getConference(),
                t.record(), t.getPlayoffSeed(), status(t),
                t.madePlayoffs(), t.wonWildCard(), t.wonDivisional(), t.wonConference(), t.wonSuperBowl(),
                settings.earned(t, s), settings.maxPossible(t, s),
                bid, quantityAt(t.getId(), Side.BUY, bid),
                ask, quantityAt(t.getId(), Side.SELL, ask),
                lastPrice.get(t.getId()), marks.get(t.getId()),
                myPosition, t.getSettledValue(),
                o == null ? null : o.expectedValue(),
                c == null ? null : c[0], c == null ? null : c[1], c == null ? null : c[2],
                c == null ? null : c[3], c == null ? null : c[4],
                mineAt(t.getId(), Side.BUY, bid), mineAt(t.getId(), Side.SELL, ask),
                t.getLeague());
        }

        AccountView account(Long playerId) {
            long cash = cashOf(playerId, s);
            Commitments c = commitments(playerId, max, null);
            long positionsValue = 0;
            for (PlayoffPosition p : positions.findByPlayerId(playerId)) {
                positionsValue += p.getQuantity() * marks.getOrDefault(p.getTeamId(), 0L);
            }
            return new AccountView(cash, c.reservedForShorts(), c.heldForOrders(),
                cash - c.total(), cash + positionsValue);
        }

        OrderView order(PlayoffOrder o) {
            NflTeam t = teamsById.get(o.getTeamId());
            return new OrderView(o.getId(), o.getTeamId(),
                t == null ? "" : t.getAbbreviation(), t == null ? "" : t.getDisplayName(),
                o.getSide().name(), o.getPrice(), o.getQuantity(), o.getRemaining(),
                o.getStatus().name(), instant(o.getCreatedAt()));
        }
    }

    private static final Comparator<NflTeam> TEAM_ORDER = Comparator
        .comparing((NflTeam t) -> League.isNfl(t) ? 0 : 1)
        .thenComparing(t -> t.getConference() == null ? "ZZZ" : t.getConference())
        .thenComparing(t -> t.getPlayoffSeed() == null ? 99 : t.getPlayoffSeed())
        .thenComparing(t -> t.getDisplayName() == null ? "" : t.getDisplayName());

    static String status(NflTeam t) {
        if (t.wonSuperBowl()) return "CHAMPION";
        if (t.isSettled() && !t.madePlayoffs()) return "MISSED_PLAYOFFS";
        if (t.eliminated() || t.isSettled()) return "ELIMINATED";
        if (t.madePlayoffs()) return "IN_PLAYOFFS";
        return "REGULAR_SEASON";
    }

    RulesView rules(PlayoffSettings s) {
        return new RulesView(s.getStartingPoints(), s.getPayoutPlayoffs(), s.getPayoutWildCard(),
            s.getPayoutDivisional(), s.getPayoutConference(), s.getPayoutSuperBowl(), settings.maxValue(s),
            Boolean.TRUE.equals(s.getByeCountsAsWin()), Boolean.TRUE.equals(s.getTradingOpen()),
            s.getSeason(), Boolean.TRUE.equals(s.getFieldSet()), instant(s.getLastSyncAt()), s.getLastSyncMessage());
    }

    /** Stored times are server-local (UTC on Railway); send them with the zone so browsers show local time. */
    private static Instant instant(LocalDateTime t) {
        return t == null ? null : t.atZone(ZoneId.systemDefault()).toInstant();
    }

    private Map<Long, Long> myPositions(Long playerId) {
        return positions.findByPlayerId(playerId).stream()
            .collect(Collectors.toMap(PlayoffPosition::getTeamId, PlayoffPosition::getQuantity));
    }

    public MarketView marketView(Long playerId) {
        oddsService.ensureLoaded();
        PlayoffSettings s = settings.get();
        return readTx.execute(status -> {
            Snapshot snap = new Snapshot(s);
            snap.viewer = playerId;
            Map<Long, Long> mine = myPositions(playerId);
            List<TeamRow> rows = snap.teamList.stream()
                .map(t -> snap.row(t, mine.getOrDefault(t.getId(), 0L)))
                .toList();
            return new MarketView(rules(s), snap.account(playerId), oddsService.info(), rows);
        });
    }

    public TeamView teamView(Long playerId, Long teamId) {
        oddsService.ensureLoaded();
        PlayoffSettings s = settings.get();
        return readTx.execute(status -> {
            Snapshot snap = new Snapshot(s);
            snap.viewer = playerId;
            NflTeam t = snap.teamsById.get(teamId);
            if (t == null) throw PlayoffException.notFound("No such team.");
            long myPosition = myPositions(playerId).getOrDefault(teamId, 0L);
            List<PlayoffOrder> open = snap.openByTeam.getOrDefault(teamId, List.of());
            List<BookLevel> bids = levels(open, Side.BUY);
            List<BookLevel> asks = levels(open, Side.SELL);
            List<TradeView> recent = trades.findTop25ByTeamIdOrderByIdDesc(teamId).stream()
                .map(x -> new TradeView(x.getPrice(), x.getQuantity(), instant(x.getCreatedAt())))
                .toList();
            List<OrderView> mine = open.stream()
                .filter(o -> o.getPlayerId().equals(playerId))
                .sorted(Comparator.comparing(PlayoffOrder::getSide).thenComparing(PlayoffOrder::getPrice, Comparator.reverseOrder()))
                .map(snap::order)
                .toList();
            return new TeamView(snap.row(t, myPosition), rules(s), snap.account(playerId), oddsService.info(),
                bids, asks, recent, mine);
        });
    }

    /** Open orders on one side added up by price: best price first. */
    private static List<BookLevel> levels(List<PlayoffOrder> open, Side side) {
        Comparator<Long> bestFirst = side == Side.BUY ? Comparator.reverseOrder() : Comparator.naturalOrder();
        Map<Long, long[]> byPrice = new TreeMap<>(bestFirst);
        for (PlayoffOrder o : open) {
            if (o.getSide() != side) continue;
            long[] agg = byPrice.computeIfAbsent(o.getPrice(), k -> new long[2]);
            agg[0] += o.getRemaining();
            agg[1] += 1;
        }
        return byPrice.entrySet().stream()
            .limit(BOOK_DEPTH)
            .map(e -> new BookLevel(e.getKey(), e.getValue()[0], (int) e.getValue()[1]))
            .toList();
    }

    public PortfolioView portfolioView(Long playerId) {
        oddsService.ensureLoaded();
        PlayoffSettings s = settings.get();
        return readTx.execute(status -> {
            Snapshot snap = new Snapshot(s);
            snap.viewer = playerId;
            List<PositionView> held = positions.findByPlayerId(playerId).stream()
                .filter(p -> snap.teamsById.containsKey(p.getTeamId()))
                .map(p -> {
                    NflTeam t = snap.teamsById.get(p.getTeamId());
                    long mark = snap.marks.getOrDefault(t.getId(), 0L);
                    return new PositionView(snap.row(t, p.getQuantity()), p.getQuantity(), mark, p.getQuantity() * mark);
                })
                .sorted(Comparator.comparingLong((PositionView v) -> Math.abs(v.value())).reversed())
                .toList();
            List<OrderView> open = orders.findByPlayerIdAndStatus(playerId, Status.OPEN).stream()
                .sorted(Comparator.comparing(PlayoffOrder::getCreatedAt).reversed())
                .map(snap::order)
                .toList();
            List<SettlementView> paid = settlements.findByPlayerIdOrderByIdDesc(playerId).stream()
                .map(x -> {
                    NflTeam t = snap.teamsById.get(x.getTeamId());
                    return new SettlementView(t == null ? "" : t.getAbbreviation(), t == null ? "" : t.getDisplayName(),
                        x.getQuantity(), x.getValuePerShare(), x.getAmount(), instant(x.getCreatedAt()));
                })
                .toList();
            return new PortfolioView(snap.account(playerId), held, open, paid);
        });
    }

    public List<LeaderRow> leaderboard(Long viewerId) {
        return leaderboard(viewerId, null);
    }

    /**
     * Players ranked by estimated value. With {@code only}, just those players,
     * ranked among themselves (a group leaderboard); null means everyone.
     */
    public List<LeaderRow> leaderboard(Long viewerId, java.util.Set<Long> only) {
        PlayoffSettings s = settings.get();
        return readTx.execute(status -> {
            Snapshot snap = new Snapshot(s);
            Map<Long, Long> cash = accounts.findAll().stream()
                .collect(Collectors.toMap(PlayoffAccount::getPlayerId, PlayoffAccount::getCash));
            Map<Long, Long> positionValue = new HashMap<>();
            for (PlayoffPosition p : positions.findAll()) {
                positionValue.merge(p.getPlayerId(), p.getQuantity() * snap.marks.getOrDefault(p.getTeamId(), 0L), Long::sum);
            }
            record Entry(PlayoffUser u, long points, long value) {}
            List<Entry> entries = users.findAll().stream()
                .filter(u -> only == null || only.contains(u.getId()))
                .filter(u -> !PlayoffHouseService.HOUSE_EMAIL.equals(u.getEmail()))
                .map(u -> {
                    long pts = cash.getOrDefault(u.getId(), s.getStartingPoints());
                    return new Entry(u, pts, pts + positionValue.getOrDefault(u.getId(), 0L));
                })
                .sorted(Comparator.comparingLong(Entry::value).reversed()
                    .thenComparing(e -> e.u().getDisplayName().toLowerCase()))
                .toList();
            List<LeaderRow> rows = new ArrayList<>();
            int rank = 0;
            long prev = Long.MIN_VALUE;
            for (int i = 0; i < entries.size(); i++) {
                Entry e = entries.get(i);
                if (e.value() != prev) rank = i + 1;
                prev = e.value();
                rows.add(new LeaderRow(rank, e.u().getId(), e.u().getDisplayName(), e.value(), e.points(), e.u().getId().equals(viewerId)));
            }
            return rows;
        });
    }

    /** Team rows for the commissioner page (no player-specific data). */
    public List<TeamRow> teamRows() {
        oddsService.ensureLoaded();
        PlayoffSettings s = settings.get();
        return readTx.execute(status -> {
            Snapshot snap = new Snapshot(s);
            return snap.teamList.stream().map(t -> snap.row(t, 0L)).toList();
        });
    }
}
