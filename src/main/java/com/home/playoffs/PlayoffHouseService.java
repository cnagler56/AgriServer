package com.home.playoffs;

import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import com.home.playoffs.PlayoffOrder.Side;
import com.home.playoffs.PlayoffOrder.Status;

/**
 * The House: an automatic market maker, so there's always someone to trade
 * with even when few players are online.
 *
 * For every open team with an expected value (from our model), it keeps a bid
 * below and an offer above that value, each for a random number of shares. It
 * does the same for each of the team's options whose payout is still in real
 * doubt, around the option's fair value from the same model.
 * Its prices lean against what it already holds (long: lower both prices so it
 * sells more and buys less), and once it holds the position limit in a team it
 * only quotes the side that unwinds it. It trades under the same rules and
 * points checks as everyone, from its own account, and never shows on
 * leaderboards, in player search or in groups. Players don't see who they
 * trade with, so House orders look like anyone else's.
 *
 * It requotes when someone uses the game (at most every 30 seconds) and only
 * teams whose expected value has moved or whose quote has been taken, so there's
 * no timer keeping the server awake and the book doesn't churn.
 */
@Service
public class PlayoffHouseService {

    static final String HOUSE_EMAIL = "house@gridiron.invalid";
    static final String HOUSE_NAME = "House";
    private static final long MIN_GAP_MS = 30_000;
    /** Never quote tighter than this many points either side of value. */
    private static final long MIN_HALF_SPREAD = 5;
    /** Options within this many points of the least or most they can pay aren't quoted. */
    private static final long MIN_OPTION_EDGE = 20;

    private static final Logger log = LoggerFactory.getLogger(PlayoffHouseService.class);

    private final PlayoffMarketService market;
    private final PlayoffOddsService odds;
    private final PlayoffSettingsService settings;
    private final NflTeamRepository teams;
    private final PlayoffUserRepository users;
    private final PlayoffAccountRepository accounts;
    private final PlayoffOrderRepository orders;
    private final PlayoffPositionRepository positions;
    private final PasswordEncoder passwordEncoder;
    private final SecureRandom random = new SecureRandom();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile Instant lastRun = Instant.EPOCH;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "playoffs-house");
        t.setDaemon(true);
        return t;
    });

    public PlayoffHouseService(PlayoffMarketService market, PlayoffOddsService odds, PlayoffSettingsService settings,
                               NflTeamRepository teams, PlayoffUserRepository users, PlayoffAccountRepository accounts,
                               PlayoffOrderRepository orders, PlayoffPositionRepository positions,
                               PasswordEncoder passwordEncoder) {
        this.market = market;
        this.odds = odds;
        this.settings = settings;
        this.teams = teams;
        this.users = users;
        this.accounts = accounts;
        this.orders = orders;
        this.positions = positions;
        this.passwordEncoder = passwordEncoder;
    }

    /** Requote in the background if it's on and hasn't run in the last 30 seconds. Returns immediately. */
    public void refreshSoon() {
        if (!Boolean.TRUE.equals(settings.get().getHouseEnabled())) return;
        if (Instant.now().isBefore(lastRun.plusMillis(MIN_GAP_MS))) return;
        if (!running.compareAndSet(false, true)) return;
        executor.submit(() -> {
            try {
                refreshNow();
            } catch (Exception e) {
                log.warn("[PLAYOFFS] House requote failed: {}", e.getMessage());
            } finally {
                running.set(false);
            }
        });
    }

    /** Requote now. Returns how many teams got new quotes. If the House is off, pulls its quotes instead. */
    public int refreshNow() {
        lastRun = Instant.now();
        odds.ensureLoaded();
        return market.locked(() -> {
            PlayoffSettings s = settings.get();
            Long houseId = ensureHouse(s).getId();
            if (!Boolean.TRUE.equals(s.getHouseEnabled())) {
                for (NflTeam t : teams.findAll()) market.cancelOpenInLock(houseId, t.getId());
                return 0;
            }
            if (!Boolean.TRUE.equals(s.getTradingOpen())) return 0;
            return requoteAll(s, houseId);
        });
    }

    /**
     * The commissioner has the House trade against one player's order at that
     * order's price. quantity null means all that's left. Returns a sentence
     * saying what happened.
     */
    public String fillOrder(Long orderId, Long quantity) {
        return market.locked(() -> {
            PlayoffSettings s = settings.get();
            Long houseId = ensureHouse(s).getId();
            PlayoffOrder o = orders.findById(orderId).orElseThrow(() -> PlayoffException.notFound("No such order."));
            NflTeam t = teams.findById(o.getTeamId()).orElse(null);
            PlayoffViews.Fill f = market.fillOrderInLock(houseId, orderId, quantity);
            Instrument inst = Instrument.parse(o.getInstrument());
            String what = (t == null ? "" : t.getAbbreviation() + " ")
                + (inst.isShares() ? inst.unit(f.quantity()) : inst.label() + " " + inst.unit(f.quantity()));
            return "The House " + (o.getSide() == Side.SELL ? "bought " : "sold ") + f.quantity() + " " + what
                + " at " + f.price() + ".";
        });
    }

    /** The House's player id (creating its account on first use), for summaries. */
    public Long houseId() {
        return users.findByEmail(HOUSE_EMAIL).map(PlayoffUser::getId).orElse(null);
    }

    public static boolean isHouse(PlayoffUser u) {
        return u != null && HOUSE_EMAIL.equals(u.getEmail());
    }

    /** Quote settings for one pass, plus the points the House still has free to quote with. */
    private static final class Pass {
        final Long houseId;
        final long spreadPct, minShares, maxShares, maxPos;
        long budget;

        Pass(Long houseId, PlayoffSettings s, long budget) {
            this.houseId = houseId;
            this.spreadPct = Math.max(1, s.getHouseSpreadPercent());
            this.minShares = Math.max(1, s.getHouseMinShares());
            this.maxShares = Math.max(minShares, s.getHouseMaxShares());
            this.maxPos = Math.max(1, s.getHouseMaxPosition());
            this.budget = budget;
        }
    }

    private int requoteAll(PlayoffSettings s, Long houseId) {
        List<NflTeam> all = teams.findAll();
        Map<Long, PlayoffOddsService.TeamOdds> value = odds.compute(all, s);
        Map<String, List<PlayoffOrder>> mine = orders.findByPlayerIdAndStatus(houseId, Status.OPEN).stream()
            .collect(Collectors.groupingBy(o -> PlayoffMarketService.bookKey(o.getTeamId(), o.getInstrument())));
        Map<String, Long> held = new HashMap<>();
        for (PlayoffPosition p : positions.findByPlayerId(houseId))
            held.put(PlayoffMarketService.bookKey(p.getTeamId(), p.getInstrument()), p.getQuantity());

        // Checked once per pass rather than on every quote: each new quote is charged
        // the most it could ever need, so the House can't overspend, and cancelled
        // quotes only free more points for the next pass.
        Pass pass = new Pass(houseId, s, market.freePointsInLock(houseId));
        long max = settings.maxValue(s);
        List<Long> strikes = Instrument.strikes(max);

        int requoted = 0;
        for (NflTeam t : all) {
            if (t.isSettled()) continue;
            PlayoffOddsService.TeamOdds o = value.get(t.getId());
            long lo = settings.earned(t, s);
            long hi = Math.max(lo, settings.maxPossible(t, s));

            List<Instrument> books = new ArrayList<>();
            books.add(Instrument.SHARES);
            for (long k : strikes) {
                books.add(Instrument.call(k));
                books.add(Instrument.put(k));
            }
            for (Instrument inst : books) {
                String key = PlayoffMarketService.bookKey(t.getId(), inst.code());
                List<PlayoffOrder> current = mine.getOrDefault(key, List.of());
                Long fair = o == null ? null : market.fairValue(t, inst, o, s);
                long[] r = inst.range(lo, hi);
                if (fair == null || !worthQuoting(inst, fair, r)) {
                    // No value to quote around (or nothing left to trade on): don't guess, pull any old quotes.
                    if (!current.isEmpty()) market.cancelOpenInLock(houseId, t.getId(), inst.code());
                    continue;
                }
                if (quoteBook(pass, t, inst, fair, r[0], r[1], held.getOrDefault(key, 0L), current, max)) requoted++;
            }
        }
        return requoted;
    }

    /**
     * Shares are always quoted. An option is quoted only while its payout is
     * still in real doubt: not when it's almost sure to pay nothing, or almost
     * sure to pay the most it still can.
     */
    private static boolean worthQuoting(Instrument inst, long fair, long[] range) {
        if (inst.isShares()) return true;
        if (range[1] <= range[0]) return false;
        long edge = Math.max(MIN_OPTION_EDGE, (range[1] - range[0]) / 100);
        return fair - range[0] >= edge && range[1] - fair >= edge;
    }

    /** Put a bid and an offer around fair value in one book. Returns whether it placed new quotes. */
    private boolean quoteBook(Pass p, NflTeam t, Instrument inst, long fair, long lo, long hi, long q,
                              List<PlayoffOrder> current, long max) {
        long half = Math.max(MIN_HALF_SPREAD, Math.round(fair * p.spreadPct / 200.0));
        // Lean against inventory: holding a lot pushes both prices down (sell more, buy less).
        long skew = Math.round(half * Math.max(-1.0, Math.min(1.0, (double) q / p.maxPos)));
        long cap = inst.cap(max);
        long bid = Math.max(Math.max(1, lo), fair - half - skew);
        long ask = Math.min(Math.min(hi, cap), fair + half - skew);
        boolean wantBid = q < p.maxPos && bid < hi && bid >= 1;
        boolean wantAsk = q > -p.maxPos && ask > Math.max(bid, lo) && ask >= 1;
        if (wantBid && wantAsk && bid >= ask) wantBid = false;

        PlayoffOrder curBid = current.stream().filter(x -> x.getSide() == Side.BUY).findFirst().orElse(null);
        PlayoffOrder curAsk = current.stream().filter(x -> x.getSide() == Side.SELL).findFirst().orElse(null);
        long tolerance = Math.max(1, half / 4);
        boolean bidOk = wantBid ? curBid != null && Math.abs(curBid.getPrice() - bid) <= tolerance : curBid == null;
        boolean askOk = wantAsk ? curAsk != null && Math.abs(curAsk.getPrice() - ask) <= tolerance : curAsk == null;
        if (bidOk && askOk && current.size() <= 2) return false;

        market.cancelOpenInLock(p.houseId, t.getId(), inst.code());
        boolean placed = false;
        try {
            if (wantBid) placed |= placeWithin(p, t, inst, Side.BUY, bid, max);
            if (wantAsk) placed |= placeWithin(p, t, inst, Side.SELL, ask, max);
        } catch (PlayoffException e) {
            log.info("[PLAYOFFS] House skipped {} {}: {}", t.getAbbreviation(), inst.label(), e.getMessage());
        }
        return placed;
    }

    /** Place one House quote if the pass's budget covers the most it could need. */
    private boolean placeWithin(Pass p, NflTeam t, Instrument inst, Side side, long price, long max) {
        long qty = size(p.minShares, p.maxShares);
        long need = PlayoffMarketService.standaloneNeed(inst, side, price, qty, max);
        if (need > p.budget) return false;
        p.budget -= need;
        market.placeInLock(p.houseId, t.getId(), inst, side, price, qty, false, true);
        return true;
    }

    private long size(long min, long max) {
        return min + (long) random.nextInt((int) Math.min(Integer.MAX_VALUE, max - min + 1));
    }

    /** Find or create the House's player row and its well-funded account. Call inside the market lock. */
    private PlayoffUser ensureHouse(PlayoffSettings s) {
        PlayoffUser u = users.findByEmail(HOUSE_EMAIL).orElseGet(() -> {
            PlayoffUser h = new PlayoffUser();
            h.setEmail(HOUSE_EMAIL);
            h.setDisplayName(HOUSE_NAME);
            // Nobody can sign in as the House: its password is random and never stored anywhere else.
            byte[] secret = new byte[32];
            random.nextBytes(secret);
            h.setPasswordHash(passwordEncoder.encode(java.util.Base64.getEncoder().encodeToString(secret)));
            h.setCreatedAt(LocalDateTime.now());
            return users.save(h);
        });
        if (accounts.findById(u.getId()).isEmpty()) {
            PlayoffAccount a = new PlayoffAccount();
            a.setPlayerId(u.getId());
            a.setCash(s.getHouseBankroll());
            accounts.save(a);
        }
        return u;
    }
}
