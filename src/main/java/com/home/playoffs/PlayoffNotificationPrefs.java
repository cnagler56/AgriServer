package com.home.playoffs;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * What a player wants to hear about, and how: in the notifications list
 * ("app") and/or as a push alert on their devices ("push"). A player with no
 * row gets the defaults. Columns are nullable so new ones can be added later
 * without touching old rows; the getters fill in the defaults.
 */
@Entity
@Table(name = "playoff_notification_prefs")
public class PlayoffNotificationPrefs {

    static final long DEFAULT_PRICE_MOVE = 500;

    @Id
    private Long playerId;

    private Boolean tradeApp, tradePush;
    private Boolean payoutApp, payoutPush;
    private Boolean resultApp, resultPush;
    private Boolean priceApp, pricePush;
    private Boolean directApp, directPush;
    private Boolean groupApp, groupPush;
    /** Points a team's last trade has to move before a price alert. */
    private Long priceMove;

    public Long getPlayerId() { return playerId; }
    public void setPlayerId(Long playerId) { this.playerId = playerId; }

    private static boolean or(Boolean v, boolean dflt) { return v == null ? dflt : v; }

    public boolean isTradeApp() { return or(tradeApp, true); }
    public boolean isTradePush() { return or(tradePush, true); }
    public boolean isPayoutApp() { return or(payoutApp, true); }
    public boolean isPayoutPush() { return or(payoutPush, true); }
    public boolean isResultApp() { return or(resultApp, true); }
    public boolean isResultPush() { return or(resultPush, true); }
    public boolean isPriceApp() { return or(priceApp, true); }
    public boolean isPricePush() { return or(pricePush, false); }
    public boolean isDirectApp() { return or(directApp, true); }
    public boolean isDirectPush() { return or(directPush, true); }
    public boolean isGroupApp() { return or(groupApp, true); }
    public boolean isGroupPush() { return or(groupPush, true); }
    public long getPriceMove() { return priceMove == null || priceMove < 1 ? DEFAULT_PRICE_MOVE : priceMove; }

    public void setTradeApp(Boolean v) { tradeApp = v; }
    public void setTradePush(Boolean v) { tradePush = v; }
    public void setPayoutApp(Boolean v) { payoutApp = v; }
    public void setPayoutPush(Boolean v) { payoutPush = v; }
    public void setResultApp(Boolean v) { resultApp = v; }
    public void setResultPush(Boolean v) { resultPush = v; }
    public void setPriceApp(Boolean v) { priceApp = v; }
    public void setPricePush(Boolean v) { pricePush = v; }
    public void setDirectApp(Boolean v) { directApp = v; }
    public void setDirectPush(Boolean v) { directPush = v; }
    public void setGroupApp(Boolean v) { groupApp = v; }
    public void setGroupPush(Boolean v) { groupPush = v; }
    public void setPriceMove(Long v) { priceMove = v; }

    boolean app(PlayoffNotification.Event e) {
        return switch (e) {
            case TRADE -> isTradeApp();
            case PAYOUT -> isPayoutApp();
            case RESULT -> isResultApp();
            case PRICE -> isPriceApp();
            case DIRECT -> isDirectApp();
            case GROUP -> isGroupApp();
            case TEST -> false;
        };
    }

    boolean push(PlayoffNotification.Event e) {
        return switch (e) {
            case TRADE -> isTradePush();
            case PAYOUT -> isPayoutPush();
            case RESULT -> isResultPush();
            case PRICE -> isPricePush();
            case DIRECT -> isDirectPush();
            case GROUP -> isGroupPush();
            case TEST -> true;
        };
    }
}
