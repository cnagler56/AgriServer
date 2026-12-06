package com.home.playoffs;

import jakarta.servlet.http.HttpServletRequest;

import java.util.List;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.home.playoffs.PlayoffViews.LeaderRow;
import com.home.playoffs.PlayoffViews.MarketView;
import com.home.playoffs.PlayoffViews.PlaceResult;
import com.home.playoffs.PlayoffViews.PortfolioView;
import com.home.playoffs.PlayoffViews.QuoteResult;
import com.home.playoffs.PlayoffViews.RulesView;
import com.home.playoffs.PlayoffViews.TeamView;

/** Player endpoints for the trading game. Every one needs a signed-in player. */
@RestController
@RequestMapping("/playoffs")
public class PlayoffMarketController {

    private final PlayoffAuthService auth;
    private final PlayoffMarketService market;
    private final PlayoffSyncService sync;
    private final PlayoffScoresService scores;
    private final PlayoffSettingsService settings;
    private final PlayoffHouseService house;
    private final PlayoffRateLimiter limits;

    public PlayoffMarketController(PlayoffAuthService auth, PlayoffMarketService market, PlayoffSyncService sync,
                                   PlayoffScoresService scores, PlayoffSettingsService settings,
                                   PlayoffHouseService house, PlayoffRateLimiter limits) {
        this.limits = limits;
        this.house = house;
        this.auth = auth;
        this.market = market;
        this.sync = sync;
        this.scores = scores;
        this.settings = settings;
    }

    /**
     * instrument: "S" (or null) for shares, or an option such as "C4000" / "P2000".
     * immediateOnly: trade what you can right now and cancel the rest, instead of leaving it in the book.
     */
    public record OrderRequest(Long teamId, String instrument, PlayoffOrder.Side side, Long price, Long quantity,
                               Boolean immediateOnly) {}

    /** A bid, an offer, or both. Leave a side's fields null to skip it. instrument as for orders. */
    public record QuoteRequest(Long teamId, String instrument, Long bidPrice, Long bidQuantity,
                               Long offerPrice, Long offerQuantity) {}

    /**
     * The signed-in player's id, or null for a guest looking around before making
     * an account. Guests are limited per internet address instead of per player.
     */
    private Long viewer(String token, HttpServletRequest http) {
        PlayoffUser p = auth.findPlayerByToken(token).orElse(null);
        if (p == null) limits.check(PlayoffRateLimiter.GUEST_READS, PlayoffRateLimiter.clientAddress(http));
        return p == null ? null : p.getId();
    }

    /** Open to guests: anyone can look at the market; trading needs an account. */
    @GetMapping("/market")
    public MarketView market(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                             HttpServletRequest http) {
        Long viewer = viewer(token, http);
        // The very first visit has no teams yet; load them before answering.
        if (!sync.hasTeams()) {
            try { sync.syncNow(); } catch (PlayoffException ignored) { /* show an empty market with the sync message */ }
        } else {
            sync.syncIfStale();
        }
        house.refreshSoon();
        return market.marketView(viewer);
    }

    @GetMapping("/teams/{teamId}")
    public TeamView team(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                         @PathVariable Long teamId,
                         @RequestParam(required = false) String instrument,
                         HttpServletRequest http) {
        Long viewer = viewer(token, http);
        sync.syncIfStale();
        house.refreshSoon();
        return market.teamView(viewer, teamId, instrument);
    }

    @PostMapping("/orders")
    public PlaceResult placeOrder(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                                  @RequestBody OrderRequest req) {
        PlayoffUser p = auth.requirePlayer(token);
        limits.check(PlayoffRateLimiter.TRADING, p.getId());
        return market.placeOrder(p.getId(), req.teamId(), req.instrument(), req.side(), req.price(), req.quantity(),
            Boolean.TRUE.equals(req.immediateOnly()));
    }

    @PostMapping("/quotes")
    public QuoteResult placeQuote(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                                  @RequestBody QuoteRequest req) {
        PlayoffUser p = auth.requirePlayer(token);
        limits.check(PlayoffRateLimiter.TRADING, p.getId());
        return market.placeQuote(p.getId(), req.teamId(), req.instrument(), req.bidPrice(), req.bidQuantity(),
            req.offerPrice(), req.offerQuantity());
    }

    @DeleteMapping("/orders/{orderId}")
    public ResponseEntity<Void> cancelOrder(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                                            @PathVariable Long orderId) {
        PlayoffUser p = auth.requirePlayer(token);
        limits.check(PlayoffRateLimiter.TRADING, p.getId());
        market.cancelOrder(p.getId(), orderId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/portfolio")
    public PortfolioView portfolio(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token) {
        PlayoffUser p = auth.requirePlayer(token);
        sync.syncIfStale();
        return market.portfolioView(p.getId());
    }

    @GetMapping("/leaderboard")
    public List<LeaderRow> leaderboard(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token) {
        PlayoffUser p = auth.requirePlayer(token);
        return market.leaderboard(p.getId());
    }

    @GetMapping("/scores")
    public PlayoffScoresService.ScoresView scores(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                                                  @RequestParam(defaultValue = "NFL") String league,
                                                  HttpServletRequest http) {
        viewer(token, http);
        return scores.current(league);
    }

    @GetMapping("/rules")
    public RulesView rules(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                           HttpServletRequest http) {
        viewer(token, http);
        return market.rules(settings.get());
    }
}
