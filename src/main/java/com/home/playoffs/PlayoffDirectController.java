package com.home.playoffs;

import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.home.playoffs.PlayoffDirectService.DirectView;
import com.home.playoffs.PlayoffDirectService.OfferView;

/** Direct bids and offers between players who share a group. Every endpoint needs a signed-in player. */
@RestController
@RequestMapping("/playoffs/direct")
public class PlayoffDirectController {

    private final PlayoffAuthService auth;
    private final PlayoffDirectService direct;
    private final PlayoffRateLimiter limits;

    public PlayoffDirectController(PlayoffAuthService auth, PlayoffDirectService direct, PlayoffRateLimiter limits) {
        this.limits = limits;
        this.auth = auth;
        this.direct = direct;
    }

    /** side is the sender's: BUY sends a bid, SELL an offer. hours: 1, 4, 24 or 72. */
    public record SendRequest(Long toPlayerId, Long teamId, String instrument, PlayoffOrder.Side side, Long price,
                              Long quantity, Integer hours, String note) {}

    @GetMapping
    public DirectView view(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token) {
        return direct.view(auth.requirePlayer(token).getId());
    }

    @PostMapping
    public OfferView send(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                          @RequestBody SendRequest req) {
        PlayoffUser p = auth.requirePlayer(token);
        limits.check(PlayoffRateLimiter.TRADING, p.getId());
        return direct.send(p.getId(), req.toPlayerId(), req.teamId(), req.instrument(), req.side(), req.price(),
            req.quantity(), req.hours(), req.note());
    }

    @PostMapping("/{offerId}/accept")
    public Map<String, String> accept(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                                      @PathVariable Long offerId) {
        Long id = auth.requirePlayer(token).getId();
        limits.check(PlayoffRateLimiter.TRADING, id);
        return Map.of("message", direct.accept(id, offerId));
    }

    @PostMapping("/{offerId}/decline")
    public ResponseEntity<Void> decline(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                                        @PathVariable Long offerId) {
        direct.decline(auth.requirePlayer(token).getId(), offerId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{offerId}/cancel")
    public ResponseEntity<Void> cancel(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                                       @PathVariable Long offerId) {
        direct.cancel(auth.requirePlayer(token).getId(), offerId);
        return ResponseEntity.noContent().build();
    }
}
