package com.home.playoffs;

import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDateTime;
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
 * For every open team with an expected value (from the betting odds), it keeps
 * a bid below and an offer above that value, each for a random number of shares.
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

    /** The House's player id (creating its account on first use), for summaries. */
    public Long houseId() {
        return users.findByEmail(HOUSE_EMAIL).map(PlayoffUser::getId).orElse(null);
    }

    public static boolean isHouse(PlayoffUser u) {
        return u != null && HOUSE_EMAIL.equals(u.getEmail());
    }

    private int requoteAll(PlayoffSettings s, Long houseId) {
        List<NflTeam> all = teams.findAll();
        Map<Long, PlayoffOddsService.TeamOdds> value = odds.compute(all, s);
        Map<Long, List<PlayoffOrder>> mine = orders.findByPlayerIdAndStatus(houseId, Status.OPEN).stream()
            .collect(Collectors.groupingBy(PlayoffOrder::getTeamId));
        Map<Long, Long> held = new HashMap<>();
        for (PlayoffPosition p : positions.findByPlayerId(houseId)) held.put(p.getTeamId(), p.getQuantity());

        long spreadPct = Math.max(1, s.getHouseSpreadPercent());
        long minShares = Math.max(1, s.getHouseMinShares());
        long maxShares = Math.max(minShares, s.getHouseMaxShares());
        long maxPos = Math.max(1, s.getHouseMaxPosition());

        int requoted = 0;
        for (NflTeam t : all) {
            if (t.isSettled()) continue;
            PlayoffOddsService.TeamOdds o = value.get(t.getId());
            List<PlayoffOrder> current = mine.getOrDefault(t.getId(), List.of());
            if (o == null) {
                // No expected value (e.g. no odds for this team): don't guess, pull any old quotes.
                if (!current.isEmpty()) market.cancelOpenInLock(houseId, t.getId());
                continue;
            }
            long hi = settings.maxPossible(t, s);
            long lo = settings.earned(t, s);
            long fair = o.expectedValue();
            long q = held.getOrDefault(t.getId(), 0L);

            long half = Math.max(MIN_HALF_SPREAD, Math.round(fair * spreadPct / 200.0));
            // Lean against inventory: holding a lot pushes both prices down (sell more, buy less).
            long skew = Math.round(half * Math.max(-1.0, Math.min(1.0, (double) q / maxPos)));
            long bid = Math.max(Math.max(1, lo), fair - half - skew);
            long ask = Math.min(hi, fair + half - skew);
            boolean wantBid = q < maxPos && bid < hi && bid >= 1;
            boolean wantAsk = q > -maxPos && ask > Math.max(bid, lo) && ask >= 1;
            if (wantBid && wantAsk && bid >= ask) wantBid = false;

            PlayoffOrder curBid = current.stream().filter(x -> x.getSide() == Side.BUY).findFirst().orElse(null);
            PlayoffOrder curAsk = current.stream().filter(x -> x.getSide() == Side.SELL).findFirst().orElse(null);
            long tolerance = Math.max(1, half / 4);
            boolean bidOk = wantBid ? curBid != null && Math.abs(curBid.getPrice() - bid) <= tolerance : curBid == null;
            boolean askOk = wantAsk ? curAsk != null && Math.abs(curAsk.getPrice() - ask) <= tolerance : curAsk == null;
            if (bidOk && askOk && current.size() <= 2) continue;

            market.cancelOpenInLock(houseId, t.getId());
            try {
                if (wantBid) market.placeInLock(houseId, t.getId(), Side.BUY, bid, size(minShares, maxShares), false);
                if (wantAsk) market.placeInLock(houseId, t.getId(), Side.SELL, ask, size(minShares, maxShares), false);
                requoted++;
            } catch (PlayoffException e) {
                // e.g. the House is out of points for this quote: skip the team this round.
                log.info("[PLAYOFFS] House skipped {}: {}", t.getAbbreviation(), e.getMessage());
            }
        }
        return requoted;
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
