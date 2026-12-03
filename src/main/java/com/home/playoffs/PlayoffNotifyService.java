package com.home.playoffs;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.text.NumberFormat;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.home.playoffs.PlayoffNotification.Event;
import com.home.playoffs.PlayoffOrder.Side;

/**
 * Tells players about things that happened to them: in their notifications
 * list, and as push alerts on the devices they turned that on for, each as
 * the player chose on the My Notifications page.
 *
 * Called from inside market changes. The list entry is saved in the same
 * transaction (so it disappears if the change is rolled back); push alerts go
 * out only after the change is committed, on a background thread.
 */
@Service
public class PlayoffNotifyService {

    private static final Logger log = LoggerFactory.getLogger(PlayoffNotifyService.class);
    private static final String VAPID_PUBLIC = "vapid.public";
    private static final String VAPID_PRIVATE = "vapid.private";
    /** Who push services contact about our alerts. */
    private static final String VAPID_SUBJECT = "https://www.just4ag.com/teamexchange";

    private static final String[][] LEVEL_WINS = {
        { "made the playoffs", "won their Wild Card game", "won their Divisional game", "won the Conference championship", "won the Super Bowl" },
        { "made the College Football Playoff", "won their First Round game", "won their Quarterfinal", "won their Semifinal", "won the National Championship" },
    };

    private final PlayoffNotificationRepository notes;
    private final PlayoffNotificationPrefsRepository prefsRepo;
    private final PlayoffPushSubscriptionRepository subs;
    private final PlayoffPriceMarkRepository marks;
    private final PlayoffKeyValueRepository keyValues;
    private final PlayoffPositionRepository positions;
    private final PlayoffUserRepository users;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "playoffs-push");
        t.setDaemon(true);
        return t;
    });
    private volatile WebPush.Keys vapid;
    private volatile Long houseId;

    public PlayoffNotifyService(PlayoffNotificationRepository notes, PlayoffNotificationPrefsRepository prefsRepo,
                                PlayoffPushSubscriptionRepository subs, PlayoffPriceMarkRepository marks,
                                PlayoffKeyValueRepository keyValues, PlayoffPositionRepository positions,
                                PlayoffUserRepository users) {
        this.notes = notes;
        this.prefsRepo = prefsRepo;
        this.subs = subs;
        this.marks = marks;
        this.keyValues = keyValues;
        this.positions = positions;
        this.users = users;
    }

    // ── Sending ──────────────────────────────────────────────────────────

    PlayoffNotificationPrefs prefs(Long playerId) {
        return prefsRepo.findById(playerId).orElseGet(() -> {
            PlayoffNotificationPrefs p = new PlayoffNotificationPrefs();
            p.setPlayerId(playerId);
            return p;
        });
    }

    private boolean isHouse(Long playerId) {
        if (houseId == null) houseId = users.findByEmail(PlayoffHouseService.HOUSE_EMAIL).map(PlayoffUser::getId).orElse(null);
        return playerId.equals(houseId);
    }

    /** Notify one player about one event, as their preferences say. */
    void notify(Long playerId, Event event, String title, String body, String link) {
        if (playerId == null || isHouse(playerId)) return;
        PlayoffNotificationPrefs p = prefs(playerId);
        if (p.app(event)) {
            PlayoffNotification n = new PlayoffNotification();
            n.setPlayerId(playerId);
            n.setEvent(event);
            n.setTitle(cut(title, 120));
            n.setBody(cut(body, 500));
            n.setLink(link);
            n.setCreatedAt(LocalDateTime.now());
            notes.save(n);
        }
        if (p.push(event)) pushAfterCommit(playerId, title, body, link);
    }

    private void pushAfterCommit(Long playerId, String title, String body, String link) {
        Runnable send = () -> executor.submit(() -> pushNow(playerId, title, body, link));
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { send.run(); }
            });
        } else {
            send.run();
        }
    }

    /** Send to every device the player turned push on for. Returns how many accepted it. */
    int pushNow(Long playerId, String title, String body, String link) {
        List<PlayoffPushSubscription> list = subs.findByPlayerId(playerId);
        if (list.isEmpty()) return 0;
        String json = "{\"title\":" + quote(title) + ",\"body\":" + quote(body)
            + ",\"url\":" + quote(link == null ? "/teamexchange/notifications" : link) + ",\"tag\":\"teamexchange\"}";
        byte[] payload = json.getBytes(StandardCharsets.UTF_8);
        int ok = 0;
        for (PlayoffPushSubscription s : list) {
            try {
                int status = WebPush.send(http, s.getEndpoint(), s.getP256dh(), s.getAuth(), payload, vapidKeys(), VAPID_SUBJECT);
                if (status == 404 || status == 410) {
                    subs.delete(s); // the browser unsubscribed or the app was removed
                } else if (status >= 200 && status < 300) {
                    ok++;
                } else {
                    log.info("[PLAYOFFS] Push to player {} got HTTP {}", playerId, status);
                }
            } catch (Exception e) {
                log.info("[PLAYOFFS] Push to player {} failed: {}", playerId, e.getMessage());
            }
        }
        return ok;
    }

    /** Our push key pair, made once and kept in the database so subscriptions keep working across restarts. */
    WebPush.Keys vapidKeys() {
        WebPush.Keys k = vapid;
        if (k != null) return k;
        synchronized (this) {
            if (vapid != null) return vapid;
            String pub = keyValues.findById(VAPID_PUBLIC).map(PlayoffKeyValue::getValue).orElse(null);
            String priv = keyValues.findById(VAPID_PRIVATE).map(PlayoffKeyValue::getValue).orElse(null);
            if (pub == null || priv == null) {
                WebPush.Keys made = WebPush.generate();
                save(VAPID_PUBLIC, made.publicKey());
                save(VAPID_PRIVATE, made.privatePkcs8());
                pub = made.publicKey();
                priv = made.privatePkcs8();
            }
            vapid = new WebPush.Keys(pub, priv);
            return vapid;
        }
    }

    private void save(String name, String value) {
        PlayoffKeyValue kv = new PlayoffKeyValue();
        kv.setName(name);
        kv.setValue(value);
        keyValues.save(kv);
    }

    // ── Events ───────────────────────────────────────────────────────────

    private static String link(Long teamId) { return "/teamexchange/team?id=" + teamId; }

    static String pts(long n) { return NumberFormat.getIntegerInstance(Locale.US).format(n); }

    /** A player's resting order traded. remaining: what's still open on it. */
    void orderTraded(Long playerId, NflTeam team, Instrument inst, Side side, long qty, long price, long remaining) {
        if (team == null) return;
        String what = inst.isShares() ? team.getAbbreviation() : team.getAbbreviation() + " " + inst.label();
        String title = (side == Side.BUY ? "Bought " : "Sold ") + pts(qty) + " " + what + " at " + pts(price);
        String body = "Your " + (side == Side.BUY ? "bid" : "offer") + " on "
            + (inst.isShares() ? "the " + team.getShortName() : "the " + team.getShortName() + " " + inst.label())
            + " traded: " + (side == Side.BUY ? "bought " : "sold ") + pts(qty) + " " + inst.unit(qty) + " at " + pts(price) + "."
            + (remaining > 0 ? " " + pts(remaining) + " still open." : "");
        notify(playerId, Event.TRADE, title, body, link(team.getId()));
    }

    /** One line of a payout: a position and what it paid. */
    record PayoutLine(Instrument inst, long quantity, long each, long amount) {}

    /** A team settled: tell each holder what their positions paid, in one message. */
    void teamPaidOut(NflTeam team, long value, Map<Long, List<PayoutLine>> byPlayer) {
        for (Map.Entry<Long, List<PayoutLine>> e : byPlayer.entrySet()) {
            long total = e.getValue().stream().mapToLong(PayoutLine::amount).sum();
            StringBuilder body = new StringBuilder("The " + team.getShortName() + " paid " + pts(value) + " per share.");
            for (PayoutLine l : e.getValue()) {
                body.append(' ').append(l.quantity() < 0 ? "Short " + pts(-l.quantity()) : pts(l.quantity()))
                    .append(' ').append(l.inst().isShares() ? l.inst().unit(Math.abs(l.quantity())) : l.inst().label())
                    .append(": ").append(signed(l.amount())).append('.');
            }
            notify(e.getKey(), Event.PAYOUT, team.getAbbreviation() + " paid out: " + signed(total) + " points",
                body.toString(), "/teamexchange/portfolio");
        }
    }

    private static String signed(long n) { return (n > 0 ? "+" : "") + pts(n); }

    /** Results before a sync or a commissioner change, to compare with afterwards. */
    static Map<Long, String> resultState(Iterable<NflTeam> all) {
        Map<Long, String> out = new HashMap<>();
        for (NflTeam t : all) out.put(t.getId(), state(t));
        return out;
    }

    private static String state(NflTeam t) {
        return "" + t.madePlayoffs() + t.wonWildCard() + t.wonDivisional() + t.wonConference() + t.wonSuperBowl() + t.eliminated();
    }

    /** Tell holders about any team whose results changed since {@code before}. Teams not in before are skipped. */
    void resultsChanged(Map<Long, String> before, Iterable<NflTeam> after) {
        for (NflTeam t : after) {
            String was = before.get(t.getId());
            if (was == null || was.equals(state(t))) continue;
            List<String> news = new ArrayList<>();
            boolean[] now = { t.madePlayoffs(), t.wonWildCard(), t.wonDivisional(), t.wonConference(), t.wonSuperBowl() };
            String[] words = LEVEL_WINS[League.isNfl(t) ? 0 : 1];
            boolean[] prev = parse(was);
            for (int lv = 0; lv < 5; lv++) if (now[lv] && !prev[lv]) news.add(words[lv]);
            boolean knockedOut = t.eliminated() && !prev[5];
            if (news.isEmpty() && !knockedOut) continue;
            String title = t.getAbbreviation() + (knockedOut && news.isEmpty() ? " knocked out"
                : " " + news.get(news.size() - 1));
            String body = "The " + t.getShortName() + " "
                + (news.isEmpty() ? "" : String.join(" and ", news) + (knockedOut ? ", then " : "."))
                + (knockedOut ? "were knocked out." : "")
                + " You hold a position in them.";
            for (Long player : holders(t.getId())) notify(player, Event.RESULT, title, body.trim(), link(t.getId()));
        }
    }

    private static boolean[] parse(String s) {
        boolean[] out = new boolean[6];
        int at = 0;
        for (int i = 0; i < 6; i++) {
            boolean v = s.startsWith("true", at);
            out[i] = v;
            at += v ? 4 : 5;
        }
        return out;
    }

    private Set<Long> holders(Long teamId) {
        Set<Long> out = new LinkedHashSet<>();
        for (PlayoffPosition p : positions.findByTeamId(teamId)) if (p.getQuantity() != 0) out.add(p.getPlayerId());
        return out;
    }

    /**
     * A team's shares just traded at {@code price}: alert holders whose
     * threshold it has moved past since the last price they were told about.
     * The first trade a holder sees only sets their starting point.
     */
    void sharesTraded(NflTeam team, long price) {
        if (team == null) return;
        for (Long player : holders(team.getId())) {
            if (isHouse(player)) continue;
            PlayoffNotificationPrefs p = prefs(player);
            if (!p.isPriceApp() && !p.isPricePush()) continue;
            PlayoffPriceMark m = marks.findByPlayerIdAndTeamId(player, team.getId()).orElse(null);
            if (m == null) {
                m = new PlayoffPriceMark();
                m.setPlayerId(player);
                m.setTeamId(team.getId());
                m.setPrice(price);
                marks.save(m);
                continue;
            }
            long move = price - m.getPrice();
            if (Math.abs(move) < p.getPriceMove()) continue;
            notify(player, Event.PRICE,
                team.getAbbreviation() + (move > 0 ? " up " : " down ") + pts(Math.abs(move)) + " to " + pts(price),
                "The " + team.getShortName() + " last traded at " + pts(price) + ", " + (move > 0 ? "up " : "down ")
                    + pts(Math.abs(move)) + " from " + pts(m.getPrice()) + ".",
                link(team.getId()));
            m.setPrice(price);
            marks.save(m);
        }
    }

    private static String cut(String s, int n) { return s.length() <= n ? s : s.substring(0, n - 3) + "..."; }

    private static String quote(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                default -> { if (c < 0x20) b.append(String.format("\\u%04x", (int) c)); else b.append(c); }
            }
        }
        return b.append('"').toString();
    }
}
