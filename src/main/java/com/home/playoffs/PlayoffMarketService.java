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
import com.home.playoffs.PlayoffViews.AdminOrderView;
import com.home.playoffs.PlayoffViews.AdminOrdersView;
import com.home.playoffs.PlayoffViews.BookLevel;
import com.home.playoffs.PlayoffViews.Fill;
import com.home.playoffs.PlayoffViews.LeaderRow;
import com.home.playoffs.PlayoffViews.MarketView;
import com.home.playoffs.PlayoffViews.OptionQuote;
import com.home.playoffs.PlayoffViews.OptionRow;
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
 * Each team has one book for its shares and one for each of its options (see
 * {@link Instrument}); books never trade with each other.
 *
 * Points checks: nobody can ever owe more than they have. With M = the most one
 * unit can pay (a champion's total for a share, M - strike for a call, the
 * strike for a put), a player must always keep free
 *   - M per unit they are short (the worst case at payout), plus
 *   - price x units for each open bid, plus
 *   - (M - price) x units for each open offer that would go short.
 * Offers covered by units of the same thing the player already holds need nothing.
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
    private final PlayoffNotifyService notify;
    private final PlayoffDirectOfferRepository directOffers;

    public PlayoffMarketService(PlatformTransactionManager txManager, PlayoffSettingsService settings,
                                NflTeamRepository teams, PlayoffAccountRepository accounts,
                                PlayoffPositionRepository positions, PlayoffOrderRepository orders,
                                PlayoffTradeRepository trades, PlayoffSettlementRepository settlements,
                                PlayoffUserRepository users, PlayoffOddsService oddsService,
                                PlayoffNotifyService notify, PlayoffDirectOfferRepository directOffers) {
        this.directOffers = directOffers;
        this.oddsService = oddsService;
        this.notify = notify;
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
    public PlaceResult placeOrder(Long playerId, Long teamId, String instrument, Side side, Long price, Long quantity,
                                  boolean immediateOnly) {
        if (teamId == null) throw PlayoffException.badRequest("Choose a team.");
        if (side == null) throw PlayoffException.badRequest("Choose buy or sell.");
        Instrument inst = Instrument.parse(instrument);
        if (price == null || quantity == null)
            throw PlayoffException.badRequest("Enter a price and a number of " + inst.unit(2) + ".");
        return locked(() -> placeInLock(playerId, teamId, inst, side, price, quantity, immediateOnly, false));
    }

    /**
     * Post a bid, an offer, or both at once (making a market). Both sides go in
     * one transaction: if either is rejected, neither is placed. The bid is
     * placed first, so the offer's points check already counts it.
     */
    public QuoteResult placeQuote(Long playerId, Long teamId, String instrument, Long bidPrice, Long bidQuantity,
                                  Long offerPrice, Long offerQuantity) {
        if (teamId == null) throw PlayoffException.badRequest("Choose a team.");
        Instrument inst = Instrument.parse(instrument);
        String units = inst.unit(2);
        boolean hasBid = bidPrice != null || bidQuantity != null;
        boolean hasOffer = offerPrice != null || offerQuantity != null;
        if (!hasBid && !hasOffer) throw PlayoffException.badRequest("Enter a bid, an offer, or both.");
        if (hasBid && (bidPrice == null || bidQuantity == null))
            throw PlayoffException.badRequest("Enter both a price and a number of " + units + " for your bid.");
        if (hasOffer && (offerPrice == null || offerQuantity == null))
            throw PlayoffException.badRequest("Enter both a price and a number of " + units + " for your offer.");
        if (hasBid && hasOffer && bidPrice >= offerPrice)
            throw PlayoffException.badRequest("Your bid has to be lower than your offer.");

        return locked(() -> new QuoteResult(
            hasBid ? placeInLock(playerId, teamId, inst, Side.BUY, bidPrice, bidQuantity, false, false) : null,
            hasOffer ? placeInLock(playerId, teamId, inst, Side.SELL, offerPrice, offerQuantity, false, false) : null));
    }

    /**
     * Validate, check points, save and match one order. Must run inside {@link #locked}.
     *
     * With budgetChecked, the caller (the House, placing many quotes at once) has
     * already made sure it can afford the order, so its own points check is skipped
     * here; everyone it trades with is still checked.
     */
    PlaceResult placeInLock(Long playerId, Long teamId, Instrument inst, Side side, long price, long quantity,
                            boolean immediateOnly, boolean budgetChecked) {
        PlayoffSettings s = settings.get();
        if (!Boolean.TRUE.equals(s.getTradingOpen()))
            throw PlayoffException.badRequest("Trading is closed right now.");
        NflTeam team = teams.findById(teamId)
            .orElseThrow(() -> PlayoffException.notFound("No such team."));
        if (team.isSettled())
            throw PlayoffException.badRequest("Trading in the " + team.getShortName()
                + " has ended. Each share paid " + team.getSettledValue() + " points.");
        long max = settings.maxValue(s);
        long cap = inst.cap(max);
        if (inst.isOption() && cap < 1)
            throw PlayoffException.badRequest("The " + inst.label() + " can never pay anything, so it doesn't trade.");
        String what = side == Side.BUY ? "Bid" : "Offer";
        if (price < 1 || price > cap)
            throw PlayoffException.badRequest(what + " price must be between 1 and " + cap + ".");
        if (quantity < 1 || quantity > MAX_ORDER_QUANTITY)
            throw PlayoffException.badRequest(what + " " + inst.unit(2) + " must be between 1 and " + MAX_ORDER_QUANTITY + ".");

        for (PlayoffOrder mine : orders.findByPlayerIdAndTeamIdAndInstrumentAndStatus(playerId, teamId, inst.code(), Status.OPEN)) {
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
        order.setInstrument(inst.code());
        order.setSide(side);
        order.setPrice(price);
        order.setQuantity(quantity);
        order.setRemaining(quantity);
        order.setStatus(Status.OPEN);
        order.setCreatedAt(now);
        order.setUpdatedAt(now);

        long shortfall = budgetChecked ? 0 : committed(playerId, max, order) - account.getCash();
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
        if (!budgetChecked) counterparties.add(playerId);
        for (Long id : counterparties) {
            if (committed(id, max, null) > cashOf(id, s)) {
                throw new IllegalStateException("Playoffs points check failed for player " + id);
            }
        }
        return new PlaceResult(order.getId(), order.getStatus().name(), order.getRemaining(), fills);
    }

    /**
     * Trade one specific resting order against {@code takerId} (the House, on
     * the commissioner's say-so) at that order's price, skipping the queue: the
     * taker picks whom to trade with. quantity null means all that's left.
     * Must run inside {@link #locked}.
     */
    Fill fillOrderInLock(Long takerId, Long orderId, Long quantity) {
        PlayoffSettings s = settings.get();
        if (!Boolean.TRUE.equals(s.getTradingOpen()))
            throw PlayoffException.badRequest("Trading is closed right now.");
        PlayoffOrder o = orders.findById(orderId).orElseThrow(() -> PlayoffException.notFound("No such order."));
        if (o.getStatus() != Status.OPEN) throw PlayoffException.badRequest("That order is no longer open.");
        if (o.getPlayerId().equals(takerId)) throw PlayoffException.badRequest("That's the House's own order.");
        NflTeam team = teams.findById(o.getTeamId()).orElseThrow(() -> PlayoffException.notFound("No such team."));
        if (team.isSettled()) throw PlayoffException.badRequest("Trading in the " + team.getShortName() + " has ended.");
        long qty = quantity == null ? o.getRemaining() : quantity;
        if (qty < 1 || qty > o.getRemaining())
            throw PlayoffException.badRequest("Enter 1 to " + o.getRemaining() + ".");

        boolean takerBuys = o.getSide() == Side.SELL;
        Long buyer = takerBuys ? takerId : o.getPlayerId();
        Long seller = takerBuys ? o.getPlayerId() : takerId;
        LocalDateTime now = LocalDateTime.now();
        moveShares(buyer, seller, o.getTeamId(), o.getInstrument(), o.getPrice(), qty, s);
        reduce(o, qty, now);
        PlayoffTrade t = new PlayoffTrade();
        t.setTeamId(o.getTeamId());
        t.setInstrument(o.getInstrument());
        t.setBuyerId(buyer);
        t.setSellerId(seller);
        t.setPrice(o.getPrice());
        t.setQuantity(qty);
        t.setCreatedAt(now);
        trades.save(t);

        long max = settings.maxValue(s);
        if (committed(takerId, max, null) > cashOf(takerId, s))
            throw PlayoffException.badRequest("The House doesn't have enough points free for that trade.");
        if (committed(o.getPlayerId(), max, null) > cashOf(o.getPlayerId(), s))
            throw new IllegalStateException("Playoffs points check failed for player " + o.getPlayerId());
        Instrument inst = Instrument.parse(o.getInstrument());
        notify.orderTraded(o.getPlayerId(), team, inst, o.getSide(), qty, o.getPrice(), o.getRemaining());
        if (inst.isShares()) notify.sharesTraded(team, o.getPrice());
        return new Fill(o.getPrice(), qty);
    }

    /** Every open order from real players (not the House), for the commissioner. */
    public AdminOrdersView adminOrders(Long houseId) {
        oddsService.ensureLoaded();
        PlayoffSettings s = settings.get();
        return readTx.execute(status -> {
            Snapshot snap = new Snapshot(s);
            Map<Long, PlayoffUser> people = users.findAll().stream()
                .collect(Collectors.toMap(PlayoffUser::getId, u -> u));
            List<AdminOrderView> list = orders.findByStatus(Status.OPEN).stream()
                .filter(o -> houseId == null || !o.getPlayerId().equals(houseId))
                .map(o -> {
                    PlayoffUser u = people.get(o.getPlayerId());
                    NflTeam t = snap.teamsById.get(o.getTeamId());
                    Instrument inst = Instrument.parse(o.getInstrument());
                    Long fair = t == null ? null : fairValue(t, inst, snap.odds.get(t.getId()), s);
                    return new AdminOrderView(o.getId(), o.getPlayerId(),
                        u == null ? "Unknown" : u.getDisplayName(), u == null ? "" : u.getEmail(),
                        o.getTeamId(), t == null ? "" : t.getAbbreviation(), t == null ? "" : t.getDisplayName(),
                        t == null ? "" : t.getLeague(), inst.code(), inst.label(), o.getSide().name(),
                        o.getPrice(), o.getQuantity(), o.getRemaining(), instant(o.getCreatedAt()), fair);
                })
                .sorted(Comparator.comparing((AdminOrderView x) -> x.playerName().toLowerCase())
                    .thenComparing(AdminOrderView::playerId)
                    .thenComparing(AdminOrderView::createdAt, Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
            Long points = null, available = null;
            if (houseId != null && accounts.existsById(houseId)) {
                points = cashOf(houseId, s);
                available = points - committed(houseId, snap.max, null);
            }
            return new AdminOrdersView(points, available, list);
        });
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
        List<PlayoffOrder> book = orders.findByTeamIdAndInstrumentAndStatus(incoming.getTeamId(), incoming.getInstrument(), Status.OPEN).stream()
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

            moveShares(buyer, seller, incoming.getTeamId(), incoming.getInstrument(), price, qty, s);
            reduce(resting, qty, now);
            reduce(incoming, qty, now);

            PlayoffTrade t = new PlayoffTrade();
            t.setTeamId(incoming.getTeamId());
            t.setInstrument(incoming.getInstrument());
            t.setBuyerId(buyer);
            t.setSellerId(seller);
            t.setPrice(price);
            t.setQuantity(qty);
            t.setCreatedAt(now);
            trades.save(t);

            counterparties.add(resting.getPlayerId());
            fills.add(new Fill(price, qty));
            notify.orderTraded(resting.getPlayerId(), teams.findById(incoming.getTeamId()).orElse(null),
                Instrument.parse(incoming.getInstrument()), resting.getSide(), qty, price, resting.getRemaining());
        }
        orders.save(incoming);
        if (!fills.isEmpty() && Instrument.SHARES_CODE.equals(incoming.getInstrument()))
            notify.sharesTraded(teams.findById(incoming.getTeamId()).orElse(null), fills.get(fills.size() - 1).price());
        return fills;
    }

    private void reduce(PlayoffOrder o, long qty, LocalDateTime now) {
        o.setRemaining(o.getRemaining() - qty);
        if (o.getRemaining() == 0) o.setStatus(Status.FILLED);
        o.setUpdatedAt(now);
        orders.save(o);
    }

    private void moveShares(Long buyerId, Long sellerId, Long teamId, String instrument, long price, long qty,
                            PlayoffSettings s) {
        PlayoffAccount buyer = accountForUpdate(buyerId, s);
        PlayoffAccount seller = accountForUpdate(sellerId, s);
        buyer.setCash(buyer.getCash() - price * qty);
        seller.setCash(seller.getCash() + price * qty);
        accounts.save(buyer);
        accounts.save(seller);
        adjustPosition(buyerId, teamId, instrument, qty);
        adjustPosition(sellerId, teamId, instrument, -qty);
    }

    private void adjustPosition(Long playerId, Long teamId, String instrument, long delta) {
        PlayoffPosition p = positions.findByPlayerIdAndTeamIdAndInstrument(playerId, teamId, instrument).orElseGet(() -> {
            PlayoffPosition fresh = new PlayoffPosition();
            fresh.setPlayerId(playerId);
            fresh.setTeamId(teamId);
            fresh.setInstrument(instrument);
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

    /** Key for one book: a team's shares or one of its options. */
    static String bookKey(Long teamId, String instrument) {
        return teamId + ":" + (instrument == null ? Instrument.SHARES_CODE : instrument);
    }

    private static String capKey(String bookKey) {
        return bookKey.substring(bookKey.indexOf(':') + 1);
    }

    /** Points the player must keep free, optionally counting an order not yet saved. */
    private long committed(Long playerId, long max, PlayoffOrder extra) {
        return commitments(playerId, max, extra).total();
    }

    /** Points one order needs held for it on its own, ignoring anything already held that could cover it. */
    static long standaloneNeed(Instrument inst, Side side, long price, long quantity, long max) {
        return side == Side.BUY ? price * quantity : (inst.cap(max) - price) * quantity;
    }

    private Commitments commitments(Long playerId, long max, PlayoffOrder extra) {
        Map<String, Long> held = new HashMap<>();
        for (PlayoffPosition p : positions.findByPlayerId(playerId))
            held.put(bookKey(p.getTeamId(), p.getInstrument()), p.getQuantity());

        List<PlayoffOrder> open = new ArrayList<>(orders.findByPlayerIdAndStatus(playerId, Status.OPEN));
        // Direct bids and offers this player sent are held for exactly like open orders.
        for (PlayoffDirectOffer d : directOffers.findByFromIdAndStatusAndExpiresAtAfter(
                playerId, PlayoffDirectOffer.Status.PENDING, LocalDateTime.now())) {
            open.add(asOrder(d));
        }
        if (extra != null) open.add(extra);

        long reserved = 0;
        for (Map.Entry<String, Long> e : held.entrySet()) {
            long q = e.getValue();
            if (q < 0) reserved += Instrument.parse(capKey(e.getKey())).cap(max) * -q;
        }

        long forOrders = 0;
        Map<String, List<PlayoffOrder>> byBook = open.stream()
            .collect(Collectors.groupingBy(o -> bookKey(o.getTeamId(), o.getInstrument())));
        for (Map.Entry<String, List<PlayoffOrder>> e : byBook.entrySet()) {
            long cap = Instrument.parse(capKey(e.getKey())).cap(max);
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
                forOrders += (cap - o.getPrice()) * (o.getRemaining() - c);
            }
        }
        return new Commitments(reserved, forOrders);
    }

    /** A direct offer as an unsaved order, for points checks. */
    static PlayoffOrder asOrder(PlayoffDirectOffer d) {
        PlayoffOrder o = new PlayoffOrder();
        o.setPlayerId(d.getFromId());
        o.setTeamId(d.getTeamId());
        o.setInstrument(d.getInstrument());
        o.setSide(d.getSide());
        o.setPrice(d.getPrice());
        o.setQuantity(d.getQuantity());
        o.setRemaining(d.getQuantity());
        o.setStatus(Status.OPEN);
        return o;
    }

    /** Points the player would be short if {@code extra} were added to what's already held. Must run inside {@link #locked}. */
    long shortfallInLock(Long playerId, PlayoffOrder extra) {
        PlayoffSettings s = settings.get();
        return committed(playerId, settings.maxValue(s), extra) - cashOf(playerId, s);
    }

    /**
     * Trade a direct offer that its recipient accepted, at its price, all of it.
     * The offer must already be marked accepted (so its hold is released). Off
     * the order book: it doesn't set the last price or trigger price alerts, so
     * two friends can't move a team's price for everyone. Must run inside {@link #locked}.
     */
    void tradeDirectInLock(PlayoffDirectOffer d) {
        PlayoffSettings s = settings.get();
        if (!Boolean.TRUE.equals(s.getTradingOpen()))
            throw PlayoffException.badRequest("Trading is closed right now.");
        NflTeam team = teams.findById(d.getTeamId()).orElseThrow(() -> PlayoffException.notFound("No such team."));
        if (team.isSettled()) throw PlayoffException.badRequest("Trading in the " + team.getShortName() + " has ended.");
        boolean senderBuys = d.getSide() == Side.BUY;
        Long buyer = senderBuys ? d.getFromId() : d.getToId();
        Long seller = senderBuys ? d.getToId() : d.getFromId();
        moveShares(buyer, seller, d.getTeamId(), d.getInstrument(), d.getPrice(), d.getQuantity(), s);
        long max = settings.maxValue(s);
        long short1 = committed(d.getToId(), max, null) - cashOf(d.getToId(), s);
        if (short1 > 0)
            throw PlayoffException.badRequest("Not enough points. Taking this needs " + short1
                + " more points than you have available.");
        if (committed(d.getFromId(), max, null) > cashOf(d.getFromId(), s))
            throw PlayoffException.badRequest("The sender no longer has enough points free for this, so it can't trade.");
    }

    /** Model fair values for every team, computed once. */
    Map<Long, PlayoffOddsService.TeamOdds> oddsNow() {
        oddsService.ensureLoaded();
        return oddsService.compute(teams.findAll(), settings.get());
    }

    private PlayoffAccount accountForUpdate(Long playerId, PlayoffSettings s) {
        return accounts.findById(playerId).orElseGet(() -> {
            PlayoffAccount a = new PlayoffAccount();
            a.setPlayerId(playerId);
            a.setCash(s.getStartingPoints());
            return accounts.save(a);
        });
    }

    /** Points a player has free for new orders right now. Must run inside {@link #locked}. */
    long freePointsInLock(Long playerId) {
        PlayoffSettings s = settings.get();
        return cashOf(playerId, s) - committed(playerId, settings.maxValue(s), null);
    }

    /** A player who hasn't traded yet has no account row; they count as holding the starting points. */
    private long cashOf(Long playerId, PlayoffSettings s) {
        return accounts.findById(playerId).map(PlayoffAccount::getCash).orElse(s.getStartingPoints());
    }

    /** Cancel a player's open orders in one book (a team's shares or one option). Must run inside {@link #locked}. */
    void cancelOpenInLock(Long playerId, Long teamId, String instrument) {
        LocalDateTime now = LocalDateTime.now();
        for (PlayoffOrder o : orders.findByPlayerIdAndTeamIdAndInstrumentAndStatus(playerId, teamId, instrument, Status.OPEN)) {
            o.setStatus(Status.CANCELLED);
            o.setUpdatedAt(now);
            orders.save(o);
        }
    }

    /** Cancel all of a player's open orders on one team, shares and options. Must run inside {@link #locked}. */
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
     * Pay out every position in a team at {@code value} points per share (and
     * each option at what that value makes it pay), cancel its open orders, and
     * close its markets. Must be called inside {@link #locked}.
     */
    void settleInLock(NflTeam team, long value, PlayoffSettings s) {
        LocalDateTime now = LocalDateTime.now();
        for (PlayoffOrder o : orders.findByTeamIdAndStatus(team.getId(), Status.OPEN)) {
            o.setStatus(Status.CANCELLED);
            o.setUpdatedAt(now);
            orders.save(o);
        }
        for (PlayoffDirectOffer d : directOffers.findByTeamIdAndStatus(team.getId(), PlayoffDirectOffer.Status.PENDING)) {
            d.setStatus(PlayoffDirectOffer.Status.CLOSED);
            d.setRespondedAt(now);
            directOffers.save(d);
        }
        Map<Long, List<PlayoffNotifyService.PayoutLine>> paid = new java.util.LinkedHashMap<>();
        for (PlayoffPosition p : positions.findByTeamId(team.getId())) {
            long per = Instrument.parse(p.getInstrument()).payoff(value);
            paid.computeIfAbsent(p.getPlayerId(), k -> new ArrayList<>()).add(new PlayoffNotifyService.PayoutLine(
                Instrument.parse(p.getInstrument()), p.getQuantity(), per, p.getQuantity() * per));
            long amount = p.getQuantity() * per;
            PlayoffAccount a = accountForUpdate(p.getPlayerId(), s);
            a.setCash(a.getCash() + amount);
            accounts.save(a);

            PlayoffSettlement rec = new PlayoffSettlement();
            rec.setPlayerId(p.getPlayerId());
            rec.setTeamId(team.getId());
            rec.setInstrument(p.getInstrument());
            rec.setQuantity(p.getQuantity());
            rec.setValuePerShare(per);
            rec.setAmount(amount);
            rec.setCreatedAt(now);
            settlements.save(rec);

            positions.delete(p);
        }
        team.setSettledValue(value);
        team.setSettledAt(now);
        team.setUpdatedAt(now);
        teams.save(team);
        notify.teamPaidOut(team, value, paid);
    }

    // ── Views ────────────────────────────────────────────────────────────

    static long[] payouts(PlayoffSettings s) {
        return new long[] { s.getPayoutPlayoffs(), s.getPayoutWildCard(), s.getPayoutDivisional(),
            s.getPayoutConference(), s.getPayoutSuperBowl() };
    }

    /** Fair value of one unit of an option (or a share) by our model, or null if the model hasn't loaded. */
    Long fairValue(NflTeam t, Instrument inst, PlayoffOddsService.TeamOdds o, PlayoffSettings s) {
        if (t.isSettled()) return inst.payoff(t.getSettledValue());
        if (o == null) return null;
        if (inst.isShares()) return o.expectedValue();
        long lo = settings.earned(t, s);
        long[] range = inst.range(lo, Math.max(lo, settings.maxPossible(t, s)));
        long v = Math.round(inst.fairValue(o.chances(), payouts(s)));
        return Math.max(range[0], Math.min(range[1], v));
    }

    /** Everything a view needs about the whole market, loaded once. */
    private final class Snapshot {
        final PlayoffSettings s;
        final long max;
        final List<NflTeam> teamList;
        final Map<Long, NflTeam> teamsById;
        /** Open orders by book (see {@link #bookKey}). */
        final Map<String, List<PlayoffOrder>> openByBook;
        /** Last trade price by book. */
        final Map<String, Long> lastPrice;
        /** Share marks by team. */
        final Map<Long, Long> marks = new HashMap<>();
        /** Expected values from our model; empty if it hasn't loaded. */
        final Map<Long, PlayoffOddsService.TeamOdds> odds;
        /** The player looking, so rows can say which best prices are their own. Null on the commissioner page. */
        Long viewer;

        Snapshot(PlayoffSettings s) {
            this.s = s;
            this.max = settings.maxValue(s);
            this.teamList = teams.findAll().stream().sorted(TEAM_ORDER).toList();
            this.odds = oddsService.compute(teamList, s);
            this.teamsById = teamList.stream().collect(Collectors.toMap(NflTeam::getId, t -> t));
            this.openByBook = orders.findByStatus(Status.OPEN).stream()
                .collect(Collectors.groupingBy(o -> bookKey(o.getTeamId(), o.getInstrument())));
            this.lastPrice = trades.findLatestPerBook().stream()
                .collect(Collectors.toMap(x -> bookKey(x.getTeamId(), x.getInstrument()), PlayoffTrade::getPrice, (a, b) -> b));
            for (NflTeam t : teamList) marks.put(t.getId(), markFor(t, Instrument.SHARES));
        }

        List<PlayoffOrder> open(Long teamId, Instrument inst) {
            return openByBook.getOrDefault(bookKey(teamId, inst.code()), List.of());
        }

        Long best(Long teamId, Instrument inst, Side side) {
            return open(teamId, inst).stream()
                .filter(o -> o.getSide() == side)
                .map(PlayoffOrder::getPrice)
                .reduce((a, b) -> side == Side.BUY ? Math.max(a, b) : Math.min(a, b))
                .orElse(null);
        }

        Long quantityAt(Long teamId, Instrument inst, Side side, Long price) {
            if (price == null) return null;
            return open(teamId, inst).stream()
                .filter(o -> o.getSide() == side && o.getPrice() == price)
                .mapToLong(PlayoffOrder::getRemaining).sum();
        }

        /** The least and most one unit can still pay. */
        long[] range(NflTeam t, Instrument inst) {
            if (t.isSettled()) {
                long v = inst.payoff(t.getSettledValue());
                return new long[] { v, v };
            }
            long lo = settings.earned(t, s);
            long hi = Math.max(lo, settings.maxPossible(t, s));
            return inst.range(lo, hi);
        }

        /**
         * Current value of one unit for estimates: the last trade, else the midpoint
         * of the best bid and offer, else (for options) our model's fair value, else
         * the least it can pay; always kept between the least and most it can still pay.
         */
        long markFor(NflTeam t, Instrument inst) {
            long[] r = range(t, inst);
            if (t.isSettled()) return r[0];
            Long last = lastPrice.get(bookKey(t.getId(), inst.code()));
            long m;
            if (last != null) {
                m = last;
            } else {
                Long bid = best(t.getId(), inst, Side.BUY);
                Long ask = best(t.getId(), inst, Side.SELL);
                if (bid != null && ask != null) {
                    m = (bid + ask) / 2;
                } else if (inst.isOption()) {
                    Long fair = fairValue(t, inst, odds.get(t.getId()), s);
                    m = fair == null ? r[0] : fair;
                } else {
                    m = r[0];
                }
            }
            return Math.max(r[0], Math.min(r[1], m));
        }

        long markOf(Long teamId, String instrument) {
            Instrument inst = Instrument.parse(instrument);
            if (inst.isShares()) return marks.getOrDefault(teamId, 0L);
            NflTeam t = teamsById.get(teamId);
            return t == null ? 0 : markFor(t, inst);
        }

        /** Units of the viewer's own orders at this price. */
        long mineAt(Long teamId, Instrument inst, Side side, Long price) {
            if (price == null || viewer == null) return 0;
            return open(teamId, inst).stream()
                .filter(o -> o.getSide() == side && o.getPrice() == price && o.getPlayerId().equals(viewer))
                .mapToLong(PlayoffOrder::getRemaining).sum();
        }

        TeamRow row(NflTeam t, long myPosition) {
            Instrument sh = Instrument.SHARES;
            Long bid = best(t.getId(), sh, Side.BUY);
            Long ask = best(t.getId(), sh, Side.SELL);
            PlayoffOddsService.TeamOdds o = odds.get(t.getId());
            double[] c = o == null ? null : o.chances();
            return new TeamRow(
                t.getId(), t.getAbbreviation(), t.getDisplayName(), t.getShortName(), t.getConference(),
                t.record(), t.getPlayoffSeed(), status(t),
                t.madePlayoffs(), t.wonWildCard(), t.wonDivisional(), t.wonConference(), t.wonSuperBowl(),
                settings.earned(t, s), settings.maxPossible(t, s),
                bid, quantityAt(t.getId(), sh, Side.BUY, bid),
                ask, quantityAt(t.getId(), sh, Side.SELL, ask),
                lastPrice.get(bookKey(t.getId(), sh.code())), marks.get(t.getId()),
                myPosition, t.getSettledValue(),
                o == null ? null : o.expectedValue(),
                c == null ? null : c[0], c == null ? null : c[1], c == null ? null : c[2],
                c == null ? null : c[3], c == null ? null : c[4],
                mineAt(t.getId(), sh, Side.BUY, bid), mineAt(t.getId(), sh, Side.SELL, ask),
                t.getLeague());
        }

        OptionQuote option(NflTeam t, Instrument inst, long myPosition) {
            Long bid = best(t.getId(), inst, Side.BUY);
            Long ask = best(t.getId(), inst, Side.SELL);
            long[] r = range(t, inst);
            return new OptionQuote(inst.code(), inst.label(), inst.kind().name(), inst.strike(),
                bid, quantityAt(t.getId(), inst, Side.BUY, bid),
                ask, quantityAt(t.getId(), inst, Side.SELL, ask),
                lastPrice.get(bookKey(t.getId(), inst.code())),
                fairValue(t, inst, odds.get(t.getId()), s),
                r[0], r[1], inst.cap(max), myPosition,
                mineAt(t.getId(), inst, Side.BUY, bid), mineAt(t.getId(), inst, Side.SELL, ask));
        }

        /** The team's option chain, one row per strike. mine: the viewer's positions by book. */
        List<OptionRow> chain(NflTeam t, Map<String, Long> mine) {
            List<OptionRow> rows = new ArrayList<>();
            for (long k : Instrument.strikes(max)) {
                Instrument call = Instrument.call(k), put = Instrument.put(k);
                rows.add(new OptionRow(k,
                    option(t, call, mine.getOrDefault(bookKey(t.getId(), call.code()), 0L)),
                    option(t, put, mine.getOrDefault(bookKey(t.getId(), put.code()), 0L))));
            }
            return rows;
        }

        /** A guest (playerId null) sees the points a new account starts with. */
        AccountView account(Long playerId) {
            if (playerId == null)
                return new AccountView(s.getStartingPoints(), 0, 0, s.getStartingPoints(), s.getStartingPoints());
            long cash = cashOf(playerId, s);
            Commitments c = commitments(playerId, max, null);
            long positionsValue = 0;
            for (PlayoffPosition p : positions.findByPlayerId(playerId)) {
                positionsValue += p.getQuantity() * markOf(p.getTeamId(), p.getInstrument());
            }
            return new AccountView(cash, c.reservedForShorts(), c.heldForOrders(),
                cash - c.total(), cash + positionsValue);
        }

        OrderView order(PlayoffOrder o) {
            NflTeam t = teamsById.get(o.getTeamId());
            Instrument inst = Instrument.parse(o.getInstrument());
            return new OrderView(o.getId(), o.getTeamId(),
                t == null ? "" : t.getAbbreviation(), t == null ? "" : t.getDisplayName(),
                inst.code(), inst.label(),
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

    /** The player's shares by team. */
    private Map<Long, Long> myShares(Long playerId) {
        if (playerId == null) return Map.of();
        return positions.findByPlayerId(playerId).stream()
            .filter(p -> Instrument.SHARES_CODE.equals(p.getInstrument()))
            .collect(Collectors.toMap(PlayoffPosition::getTeamId, PlayoffPosition::getQuantity));
    }

    /** The player's positions by book (shares and options). */
    private Map<String, Long> myBooks(Long playerId) {
        if (playerId == null) return Map.of();
        return positions.findByPlayerId(playerId).stream()
            .collect(Collectors.toMap(p -> bookKey(p.getTeamId(), p.getInstrument()), PlayoffPosition::getQuantity));
    }

    /** playerId null: a guest who isn't signed in, shown the market with no positions or orders of their own. */
    public MarketView marketView(Long playerId) {
        oddsService.ensureLoaded();
        PlayoffSettings s = settings.get();
        return readTx.execute(status -> {
            Snapshot snap = new Snapshot(s);
            snap.viewer = playerId;
            Map<Long, Long> mine = myShares(playerId);
            List<TeamRow> rows = snap.teamList.stream()
                .map(t -> snap.row(t, mine.getOrDefault(t.getId(), 0L)))
                .toList();
            return new MarketView(rules(s), snap.account(playerId), oddsService.info(), rows);
        });
    }

    public TeamView teamView(Long playerId, Long teamId, String instrument) {
        Instrument inst = Instrument.parse(instrument);
        oddsService.ensureLoaded();
        PlayoffSettings s = settings.get();
        return readTx.execute(status -> {
            Snapshot snap = new Snapshot(s);
            snap.viewer = playerId;
            NflTeam t = snap.teamsById.get(teamId);
            if (t == null) throw PlayoffException.notFound("No such team.");
            Map<String, Long> mine = myBooks(playerId);
            long myShares = mine.getOrDefault(bookKey(teamId, Instrument.SHARES_CODE), 0L);
            List<PlayoffOrder> book = snap.open(teamId, inst);
            List<BookLevel> bids = levels(book, Side.BUY);
            List<BookLevel> asks = levels(book, Side.SELL);
            List<TradeView> recent = trades.findTop25ByTeamIdAndInstrumentOrderByIdDesc(teamId, inst.code()).stream()
                .map(x -> new TradeView(x.getPrice(), x.getQuantity(), instant(x.getCreatedAt())))
                .toList();
            List<OrderView> myOrders = playerId == null ? List.of()
                : orders.findByPlayerIdAndTeamIdAndStatus(playerId, teamId, Status.OPEN).stream()
                .sorted(Comparator.comparing((PlayoffOrder o) -> Instrument.parse(o.getInstrument()).kind())
                    .thenComparing(o -> Instrument.parse(o.getInstrument()).strike())
                    .thenComparing(PlayoffOrder::getSide)
                    .thenComparing(PlayoffOrder::getPrice, Comparator.reverseOrder()))
                .map(snap::order)
                .toList();
            return new TeamView(snap.row(t, myShares), rules(s), snap.account(playerId), oddsService.info(),
                inst.code(), inst.label(), bids, asks, recent, myOrders, snap.chain(t, mine));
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
            Map<Long, Long> shares = myShares(playerId);
            Map<String, Long> avg = averagePrices(playerId);
            List<PositionView> held = positions.findByPlayerId(playerId).stream()
                .filter(p -> snap.teamsById.containsKey(p.getTeamId()))
                .map(p -> {
                    NflTeam t = snap.teamsById.get(p.getTeamId());
                    Instrument inst = Instrument.parse(p.getInstrument());
                    long mark = snap.markOf(t.getId(), p.getInstrument());
                    long[] r = snap.range(t, inst);
                    return new PositionView(snap.row(t, shares.getOrDefault(t.getId(), 0L)), inst.code(), inst.label(),
                        p.getQuantity(), mark, p.getQuantity() * mark,
                        fairValue(t, inst, snap.odds.get(t.getId()), s), r[0], r[1],
                        avg.get(t.getId() + ":" + p.getInstrument() + ":" + p.getQuantity()));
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
                        Instrument.parse(x.getInstrument()).label(), x.getQuantity(), x.getValuePerShare(), x.getAmount(), instant(x.getCreatedAt()));
                })
                .toList();
            return new PortfolioView(snap.account(playerId), held, open, paid);
        });
    }

    /** Any player's portfolio, for the commissioner. */
    public PlayoffViews.PlayerPortfolioView playerPortfolio(long playerId) {
        PlayoffUser u = users.findById(playerId)
            .orElseThrow(() -> PlayoffException.notFound("No player with that id."));
        return new PlayoffViews.PlayerPortfolioView(u.getId(), u.getDisplayName(), portfolioView(u.getId()));
    }

    /**
     * The average price behind each of a player's positions, replayed from
     * their trades: buying adds to a long at the price paid, selling adds to a
     * short at the price received, trading the other way closes part of the
     * position at the same average, and crossing zero starts a new average at
     * that trade's price. Keyed "teamId:instrument:quantity", so a position
     * whose replayed quantity doesn't match what's held is left out.
     */
    private Map<String, Long> averagePrices(Long playerId) {
        record Book(long qty, double cost) {}
        Map<String, Book> books = new HashMap<>();
        for (PlayoffTrade t : trades.findByBuyerIdOrSellerIdOrderByIdAsc(playerId, playerId)) {
            if (playerId.equals(t.getBuyerId()) && playerId.equals(t.getSellerId())) continue;
            long d = playerId.equals(t.getBuyerId()) ? t.getQuantity() : -t.getQuantity();
            String key = t.getTeamId() + ":" + t.getInstrument();
            Book b = books.getOrDefault(key, new Book(0, 0));
            long q = b.qty() + d;
            double cost;
            if (b.qty() == 0 || Long.signum(b.qty()) == Long.signum(d)) cost = b.cost() + d * (double) t.getPrice();
            else if (q == 0) cost = 0;
            else if (Long.signum(q) == Long.signum(b.qty())) cost = b.cost() / b.qty() * q;
            else cost = q * (double) t.getPrice();
            books.put(key, new Book(q, cost));
        }
        Map<String, Long> out = new HashMap<>();
        books.forEach((k, b) -> {
            if (b.qty() != 0) out.put(k + ":" + b.qty(), Math.round(b.cost() / b.qty()));
        });
        return out;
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
                positionValue.merge(p.getPlayerId(), p.getQuantity() * snap.markOf(p.getTeamId(), p.getInstrument()), Long::sum);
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
