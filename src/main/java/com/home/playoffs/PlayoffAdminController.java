package com.home.playoffs;

import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.home.playoffs.PlayoffViews.AdminView;

/**
 * Commissioner endpoints. Only players whose email is listed in the
 * PLAYOFFS_ADMIN_EMAILS environment variable can use them.
 */
@RestController
@RequestMapping("/playoffs/admin")
public class PlayoffAdminController {

    private final PlayoffAuthService auth;
    private final PlayoffMarketService market;
    private final PlayoffSettingsService settings;
    private final PlayoffResultsService results;
    private final PlayoffSyncService sync;
    private final FootballData data;
    private final PlayoffHouseService house;
    private final PlayoffOrderRepository orders;

    public PlayoffAdminController(PlayoffAuthService auth, PlayoffMarketService market,
                                  PlayoffSettingsService settings, PlayoffResultsService results,
                                  PlayoffSyncService sync, FootballData data, PlayoffHouseService house,
                                  PlayoffOrderRepository orders) {
        this.data = data;
        this.house = house;
        this.orders = orders;
        this.auth = auth;
        this.market = market;
        this.settings = settings;
        this.results = results;
        this.sync = sync;
    }

    /** Any field left null is unchanged. The playoff field can only be switched on, not off. */
    public record SettingsUpdate(
        Long startingPoints,
        Long payoutPlayoffs,
        Long payoutWildCard,
        Long payoutDivisional,
        Long payoutConference,
        Long payoutSuperBowl,
        Boolean byeCountsAsWin,
        Boolean tradingOpen,
        Integer season,
        Boolean fieldSet,
        Boolean houseEnabled,
        Long houseSpreadPercent,
        Long houseMinShares,
        Long houseMaxShares,
        Long houseMaxPosition,
        Long maxPlayers) {}

    private AdminView adminView() {
        PlayoffSettings s = settings.get();
        Long houseId = house.houseId();
        PlayoffViews.PortfolioView p = houseId == null ? null : market.portfolioView(houseId);
        int quotes = houseId == null ? 0 : orders.findByPlayerIdAndStatus(houseId, PlayoffOrder.Status.OPEN).size();
        PlayoffViews.HouseView hv = new PlayoffViews.HouseView(
            Boolean.TRUE.equals(s.getHouseEnabled()), s.getHouseSpreadPercent(), s.getHouseMinShares(),
            s.getHouseMaxShares(), s.getHouseMaxPosition(), s.getHouseBankroll(),
            p == null ? null : p.account().points(), p == null ? null : p.account().estimatedValue(),
            quotes, p == null ? 0 : p.positions().size());
        return new AdminView(market.rules(s), market.teamRows(), hv,
            new PlayoffViews.PlayersView(auth.playerCount(), s.getMaxPlayers()));
    }

    /** Every player's open order, grouped by player on the page, so the House can trade against any of them. */
    @GetMapping("/orders")
    public PlayoffViews.AdminOrdersView playerOrders(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token) {
        auth.requireAdmin(token);
        return market.adminOrders(house.houseId());
    }

    /** quantity null means fill all that's left of the order. */
    public record FillRequest(Long quantity) {}

    /** The House trades against one player's order at its price. */
    @PostMapping("/orders/{orderId}/fill")
    public PlayoffViews.AdminFillResult fillOrder(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                                                 @PathVariable Long orderId,
                                                 @RequestBody(required = false) FillRequest req) {
        auth.requireAdmin(token);
        String message = house.fillOrder(orderId, req == null ? null : req.quantity());
        return new PlayoffViews.AdminFillResult(message, market.adminOrders(house.houseId()));
    }

    /** Requote the House now (or pull its quotes if it's switched off). */
    @PostMapping("/house/refresh")
    public AdminView refreshHouse(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token) {
        auth.requireAdmin(token);
        house.refreshNow();
        return adminView();
    }

    @GetMapping
    public AdminView view(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token) {
        auth.requireAdmin(token);
        return adminView();
    }

    @PutMapping("/settings")
    public AdminView updateSettings(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                                    @RequestBody SettingsUpdate u) {
        auth.requireAdmin(token);
        checkNonNegative("Starting points", u.startingPoints(), 1);
        checkNonNegative("Make playoffs payout", u.payoutPlayoffs(), 0);
        checkNonNegative("Wild Card payout", u.payoutWildCard(), 0);
        checkNonNegative("Divisional payout", u.payoutDivisional(), 0);
        checkNonNegative("Conference payout", u.payoutConference(), 0);
        checkNonNegative("Super Bowl payout", u.payoutSuperBowl(), 0);
        if (u.season() != null && (u.season() < 2000 || u.season() > 2100))
            throw PlayoffException.badRequest("Season must be a year like 2026.");
        checkNonNegative("House spread", u.houseSpreadPercent(), 1);
        checkNonNegative("House smallest quote", u.houseMinShares(), 1);
        checkNonNegative("House largest quote", u.houseMaxShares(), 1);
        checkNonNegative("House position limit", u.houseMaxPosition(), 1);
        checkNonNegative("Maximum players", u.maxPlayers(), 1);
        if (Boolean.FALSE.equals(u.fieldSet()) && Boolean.TRUE.equals(settings.get().getFieldSet()))
            throw PlayoffException.badRequest("The playoff field can't be un-set: teams that missed have already been paid out.");

        market.locked(() -> {
            PlayoffSettings s = settings.get();
            if (u.startingPoints() != null) s.setStartingPoints(u.startingPoints());
            if (u.payoutPlayoffs() != null) s.setPayoutPlayoffs(u.payoutPlayoffs());
            if (u.payoutWildCard() != null) s.setPayoutWildCard(u.payoutWildCard());
            if (u.payoutDivisional() != null) s.setPayoutDivisional(u.payoutDivisional());
            if (u.payoutConference() != null) s.setPayoutConference(u.payoutConference());
            if (u.payoutSuperBowl() != null) s.setPayoutSuperBowl(u.payoutSuperBowl());
            if (u.byeCountsAsWin() != null) s.setByeCountsAsWin(u.byeCountsAsWin());
            if (u.tradingOpen() != null) s.setTradingOpen(u.tradingOpen());
            if (u.season() != null) s.setSeason(u.season());
            if (u.houseEnabled() != null) s.setHouseEnabled(u.houseEnabled());
            if (u.houseSpreadPercent() != null) s.setHouseSpreadPercent(u.houseSpreadPercent());
            if (u.houseMinShares() != null) s.setHouseMinShares(u.houseMinShares());
            if (u.houseMaxShares() != null) s.setHouseMaxShares(u.houseMaxShares());
            if (u.houseMaxPosition() != null) s.setHouseMaxPosition(u.houseMaxPosition());
            if (u.maxPlayers() != null) s.setMaxPlayers(u.maxPlayers());
            if (s.getHouseMinShares() > s.getHouseMaxShares())
                throw PlayoffException.badRequest("The House's smallest quote can't be bigger than its largest.");
            if (settings.maxValue(s) < 1) throw PlayoffException.badRequest("At least one payout must be above 0.");
            settings.save(s);
            return null;
        });
        if (Boolean.TRUE.equals(u.fieldSet())) results.markFieldSet();
        // Apply House changes right away (switching it off pulls its quotes).
        if (u.houseEnabled() != null || u.houseSpreadPercent() != null || u.houseMinShares() != null
                || u.houseMaxShares() != null || u.houseMaxPosition() != null) {
            house.refreshNow();
        }
        return adminView();
    }

    public record CfbTeamRequest(Long espnId, Integer seed) {}

    /** FBS teams to pick from when adding a CFP team by hand. */
    @GetMapping("/cfb/fbs-teams")
    public List<FootballData.TeamInfo> fbsTeams(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token) {
        auth.requireAdmin(token);
        try {
            return data.fbsTeams().stream()
                .sorted(java.util.Comparator.comparing(FootballData.TeamInfo::displayName))
                .toList();
        } catch (Exception e) {
            throw PlayoffException.badRequest("Couldn't load the college team list right now: " + e.getMessage());
        }
    }

    /** Add one CFP team by hand, with its seed. The sync adds the whole field on its own once the bracket is out. */
    @PostMapping("/cfb/teams")
    public AdminView addCfbTeam(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                                @RequestBody CfbTeamRequest req) {
        auth.requireAdmin(token);
        if (req.espnId() == null || req.seed() == null) throw PlayoffException.badRequest("Choose a team and a seed.");
        FootballData.TeamInfo info;
        try {
            info = data.fbsTeams().stream().filter(t -> t.espnId() == req.espnId()).findFirst()
                .orElseThrow(() -> PlayoffException.notFound("No such FBS team."));
        } catch (PlayoffException e) {
            throw e;
        } catch (Exception e) {
            throw PlayoffException.badRequest("Couldn't load the college team list right now: " + e.getMessage());
        }
        results.addCfbTeam(info, req.seed(), "");
        return adminView();
    }

    /** Take a CFP team back out (only if it has no orders or trades). */
    @DeleteMapping("/cfb/teams/{teamId}")
    public AdminView removeCfbTeam(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                                   @PathVariable Long teamId) {
        auth.requireAdmin(token);
        results.removeCfbTeam(teamId);
        return adminView();
    }

    /** Any player's positions, open orders and payouts, read-only. */
    @GetMapping("/players/{playerId}/portfolio")
    public PlayoffViews.PlayerPortfolioView playerPortfolio(
            @CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
            @PathVariable Long playerId) {
        auth.requireAdmin(token);
        return market.playerPortfolio(playerId);
    }

    @PostMapping("/sync")
    public Map<String, String> syncNow(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token) {
        auth.requireAdmin(token);
        return Map.of("message", sync.syncNow());
    }

    @PutMapping("/teams/{teamId}/results")
    public AdminView setResults(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                                @PathVariable Long teamId, @RequestBody PlayoffResultsService.ResultsUpdate r) {
        auth.requireAdmin(token);
        results.setResults(teamId, r);
        return adminView();
    }

    private static void checkNonNegative(String label, Long v, long min) {
        if (v != null && v < min) throw PlayoffException.badRequest(label + " must be at least " + min + ".");
    }
}
