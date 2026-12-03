package com.home.playoffs;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** A player's notifications list, what they want to be told about, and their push-alert devices. */
@RestController
@RequestMapping("/playoffs/notifications")
public class PlayoffNotificationController {

    private static final int MAX_DEVICES = 10;

    private final PlayoffAuthService auth;
    private final PlayoffNotifyService notify;
    private final PlayoffNotificationRepository notes;
    private final PlayoffNotificationPrefsRepository prefsRepo;
    private final PlayoffPushSubscriptionRepository subs;

    public PlayoffNotificationController(PlayoffAuthService auth, PlayoffNotifyService notify,
                                         PlayoffNotificationRepository notes, PlayoffNotificationPrefsRepository prefsRepo,
                                         PlayoffPushSubscriptionRepository subs) {
        this.auth = auth;
        this.notify = notify;
        this.notes = notes;
        this.prefsRepo = prefsRepo;
        this.subs = subs;
    }

    public record NotificationView(long id, String event, String title, String body, String link, Instant time, boolean read) {}

    public record ListView(long unread, List<NotificationView> items) {}

    /** Per event: in the list (app) and as a push alert (push). priceMove: points a price must move before an alert. */
    public record PrefsView(
        boolean tradeApp, boolean tradePush,
        boolean payoutApp, boolean payoutPush,
        boolean resultApp, boolean resultPush,
        boolean priceApp, boolean pricePush,
        boolean directApp, boolean directPush,
        boolean groupApp, boolean groupPush,
        long priceMove,
        /* How many devices this player has push alerts on for. */
        int pushDevices) {}

    /** Any field left null is unchanged. */
    public record PrefsUpdate(
        Boolean tradeApp, Boolean tradePush,
        Boolean payoutApp, Boolean payoutPush,
        Boolean resultApp, Boolean resultPush,
        Boolean priceApp, Boolean pricePush,
        Boolean directApp, Boolean directPush,
        Boolean groupApp, Boolean groupPush,
        Long priceMove) {}

    /** What the browser hands over when it subscribes: its push endpoint and keys. */
    public record PushSubscription(String endpoint, Map<String, String> keys) {}

    public record EndpointRequest(String endpoint) {}

    private static Instant instant(LocalDateTime t) {
        return t == null ? null : t.atZone(ZoneId.systemDefault()).toInstant();
    }

    @GetMapping
    public ListView list(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token) {
        PlayoffUser p = auth.requirePlayer(token);
        List<NotificationView> items = notes.findTop100ByPlayerIdOrderByIdDesc(p.getId()).stream()
            .map(n -> new NotificationView(n.getId(), n.getEvent().name(), n.getTitle(), n.getBody(), n.getLink(),
                instant(n.getCreatedAt()), n.getReadAt() != null))
            .toList();
        return new ListView(notes.countByPlayerIdAndReadAtIsNull(p.getId()), items);
    }

    @GetMapping("/unread")
    public Map<String, Long> unread(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token) {
        PlayoffUser p = auth.requirePlayer(token);
        return Map.of("unread", notes.countByPlayerIdAndReadAtIsNull(p.getId()));
    }

    @PostMapping("/read-all")
    public ResponseEntity<Void> readAll(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token) {
        PlayoffUser p = auth.requirePlayer(token);
        notes.markAllRead(p.getId(), LocalDateTime.now());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{id}/read")
    public ResponseEntity<Void> read(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                                     @PathVariable Long id) {
        PlayoffUser p = auth.requirePlayer(token);
        PlayoffNotification n = notes.findById(id).filter(x -> x.getPlayerId().equals(p.getId()))
            .orElseThrow(() -> PlayoffException.notFound("No such notification."));
        if (n.getReadAt() == null) {
            n.setReadAt(LocalDateTime.now());
            notes.save(n);
        }
        return ResponseEntity.noContent().build();
    }

    private PrefsView view(Long playerId) {
        PlayoffNotificationPrefs x = notify.prefs(playerId);
        return new PrefsView(x.isTradeApp(), x.isTradePush(), x.isPayoutApp(), x.isPayoutPush(),
            x.isResultApp(), x.isResultPush(), x.isPriceApp(), x.isPricePush(),
            x.isDirectApp(), x.isDirectPush(), x.isGroupApp(), x.isGroupPush(), x.getPriceMove(), subs.findByPlayerId(playerId).size());
    }

    @GetMapping("/prefs")
    public PrefsView prefs(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token) {
        return view(auth.requirePlayer(token).getId());
    }

    @PutMapping("/prefs")
    public PrefsView savePrefs(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                               @RequestBody PrefsUpdate u) {
        PlayoffUser p = auth.requirePlayer(token);
        if (u.priceMove() != null && (u.priceMove() < 1 || u.priceMove() > 100_000))
            throw PlayoffException.badRequest("The price move has to be between 1 and 100,000 points.");
        PlayoffNotificationPrefs x = notify.prefs(p.getId());
        if (u.tradeApp() != null) x.setTradeApp(u.tradeApp());
        if (u.tradePush() != null) x.setTradePush(u.tradePush());
        if (u.payoutApp() != null) x.setPayoutApp(u.payoutApp());
        if (u.payoutPush() != null) x.setPayoutPush(u.payoutPush());
        if (u.resultApp() != null) x.setResultApp(u.resultApp());
        if (u.resultPush() != null) x.setResultPush(u.resultPush());
        if (u.priceApp() != null) x.setPriceApp(u.priceApp());
        if (u.pricePush() != null) x.setPricePush(u.pricePush());
        if (u.directApp() != null) x.setDirectApp(u.directApp());
        if (u.directPush() != null) x.setDirectPush(u.directPush());
        if (u.groupApp() != null) x.setGroupApp(u.groupApp());
        if (u.groupPush() != null) x.setGroupPush(u.groupPush());
        if (u.priceMove() != null) x.setPriceMove(u.priceMove());
        prefsRepo.save(x);
        return view(p.getId());
    }

    /** The public key browsers need to subscribe to our push alerts. */
    @GetMapping("/push/key")
    public Map<String, String> pushKey(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token) {
        auth.requirePlayer(token);
        return Map.of("publicKey", notify.vapidKeys().publicKey());
    }

    /** Turn push alerts on for this device. Re-subscribing the same device just updates it. */
    @PostMapping("/push/subscribe")
    public PrefsView subscribe(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                               @RequestBody PushSubscription body) {
        PlayoffUser p = auth.requirePlayer(token);
        String endpoint = body == null ? null : body.endpoint();
        String key = body == null || body.keys() == null ? null : body.keys().get("p256dh");
        String secret = body == null || body.keys() == null ? null : body.keys().get("auth");
        if (endpoint == null || key == null || key.length() > 200 || secret == null || secret.length() > 100)
            throw PlayoffException.badRequest("This browser sent an incomplete push subscription.");
        if (endpoint.length() > 1000 || !isPushService(endpoint))
            throw PlayoffException.badRequest("This browser's push service isn't supported. Try Chrome, Edge, Firefox or Safari.");
        PlayoffPushSubscription s = subs.findByEndpoint(endpoint).orElseGet(PlayoffPushSubscription::new);
        if (s.getId() == null && subs.findByPlayerId(p.getId()).size() >= MAX_DEVICES)
            throw PlayoffException.badRequest("Push alerts are on for " + MAX_DEVICES + " devices already. Turn one off first.");
        s.setPlayerId(p.getId());
        s.setEndpoint(endpoint);
        s.setP256dh(key);
        s.setAuth(secret);
        s.setCreatedAt(LocalDateTime.now());
        subs.save(s);
        return view(p.getId());
    }

    /** Browsers' push services. Anything else is refused, so nobody can point our server at other sites. */
    private static final List<String> PUSH_HOSTS = List.of(
        "fcm.googleapis.com", "android.googleapis.com", "push.services.mozilla.com",
        "notify.windows.com", "push.apple.com");

    static boolean isPushService(String endpoint) {
        try {
            java.net.URI u = java.net.URI.create(endpoint);
            String host = u.getHost();
            if (!"https".equals(u.getScheme()) || host == null || u.getPort() != -1) return false;
            return PUSH_HOSTS.stream().anyMatch(h -> host.equals(h) || host.endsWith("." + h));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    @PostMapping("/push/unsubscribe")
    public PrefsView unsubscribe(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                                 @RequestBody EndpointRequest body) {
        PlayoffUser p = auth.requirePlayer(token);
        if (body != null && body.endpoint() != null) {
            subs.findByEndpoint(body.endpoint()).filter(s -> s.getPlayerId().equals(p.getId())).ifPresent(subs::delete);
        }
        return view(p.getId());
    }

    /** Send a test alert to every device the player has push on for. */
    @PostMapping("/push/test")
    public Map<String, Object> test(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token) {
        PlayoffUser p = auth.requirePlayer(token);
        int sent = notify.pushNow(p.getId(), "Team Exchange test",
            "Push alerts are working on this device.", "/teamexchange/notifications");
        return Map.of("sent", sent);
    }
}
