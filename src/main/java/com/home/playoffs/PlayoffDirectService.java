package com.home.playoffs;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.springframework.stereotype.Service;

import com.home.playoffs.PlayoffDirectOffer.Status;
import com.home.playoffs.PlayoffNotification.Event;
import com.home.playoffs.PlayoffOrder.Side;

/**
 * Direct bids and offers between two players who share a group. The sender
 * names the player, the team (shares or an option), buy or sell, price and
 * quantity; only that player can accept it, all at once, before it expires.
 * The sender can cancel it, the recipient can decline it.
 */
@Service
public class PlayoffDirectService {

    static final int MAX_PENDING_SENT = 25;
    static final List<Integer> EXPIRY_HOURS = List.of(1, 4, 24, 72);
    private static final int MAX_NOTE = 140;

    private final PlayoffMarketService market;
    private final PlayoffDirectOfferRepository offers;
    private final PlayoffGroupMemberRepository members;
    private final PlayoffGroupRepository groups;
    private final PlayoffUserRepository users;
    private final NflTeamRepository teams;
    private final PlayoffSettingsService settings;
    private final PlayoffNotifyService notify;

    public PlayoffDirectService(PlayoffMarketService market, PlayoffDirectOfferRepository offers,
                                PlayoffGroupMemberRepository members, PlayoffGroupRepository groups,
                                PlayoffUserRepository users, NflTeamRepository teams,
                                PlayoffSettingsService settings, PlayoffNotifyService notify) {
        this.market = market;
        this.offers = offers;
        this.members = members;
        this.groups = groups;
        this.users = users;
        this.teams = teams;
        this.settings = settings;
        this.notify = notify;
    }

    // ── Views ────────────────────────────────────────────────────────────

    /** Someone you can send to, and the groups you share with them. */
    public record Person(long playerId, String displayName, String groups) {}

    public record TeamChoice(long teamId, String abbreviation, String displayName, String league) {}

    /**
     * One direct bid or offer as the viewer sees it. sent: the viewer sent it.
     * youBuy: if it trades, the viewer buys (else sells). status adds EXPIRED
     * for a pending one past its time.
     */
    public record OfferView(long id, boolean sent, long otherId, String otherName,
                            long teamId, String abbreviation, String teamName,
                            String instrument, String instrumentLabel, boolean youBuy,
                            long price, long quantity, String status, String note,
                            Instant createdAt, Instant expiresAt, Instant respondedAt, Long fairValue) {}

    public record DirectView(List<Person> people, List<TeamChoice> teams, List<Long> strikes, long maxValue,
                             List<Integer> expiryHours, boolean tradingOpen,
                             List<OfferView> incoming, List<OfferView> sent, List<OfferView> history) {}

    public DirectView view(Long playerId) {
        PlayoffSettings s = settings.get();
        long max = settings.maxValue(s);
        Map<Long, PlayoffOddsService.TeamOdds> odds = market.oddsNow();
        Map<Long, NflTeam> teamsById = new HashMap<>();
        teams.findAll().forEach(t -> teamsById.put(t.getId(), t));

        List<PlayoffDirectOffer> mine = offers.findTop60ByFromIdOrToIdOrderByIdDesc(playerId, playerId);
        Set<Long> ids = new HashSet<>();
        mine.forEach(d -> { ids.add(d.getFromId()); ids.add(d.getToId()); });
        Map<Long, String> names = new HashMap<>();
        users.findAllById(ids).forEach(u -> names.put(u.getId(), u.getDisplayName()));

        LocalDateTime now = LocalDateTime.now();
        List<OfferView> incoming = new ArrayList<>(), sent = new ArrayList<>(), history = new ArrayList<>();
        for (PlayoffDirectOffer d : mine) {
            NflTeam t = teamsById.get(d.getTeamId());
            OfferView v = view(d, playerId, t, names, now, t == null ? null
                : market.fairValue(t, Instrument.parse(d.getInstrument()), odds.get(t.getId()), s));
            if (d.isLive(now)) (v.sent() ? sent : incoming).add(v);
            else if (history.size() < 30) history.add(v);
        }

        List<TeamChoice> choices = teamsById.values().stream()
            .filter(t -> !t.isSettled())
            .sorted(Comparator.comparing((NflTeam t) -> League.isNfl(t) ? 0 : 1)
                .thenComparing(t -> t.getDisplayName() == null ? "" : t.getDisplayName()))
            .map(t -> new TeamChoice(t.getId(), t.getAbbreviation(), t.getDisplayName(), t.getLeague()))
            .toList();
        return new DirectView(people(playerId), choices, Instrument.strikes(max), max, EXPIRY_HOURS,
            Boolean.TRUE.equals(s.getTradingOpen()), incoming, sent, history);
    }

    private OfferView view(PlayoffDirectOffer d, Long viewer, NflTeam t, Map<Long, String> names,
                           LocalDateTime now, Long fair) {
        boolean sent = d.getFromId().equals(viewer);
        long other = sent ? d.getToId() : d.getFromId();
        boolean senderBuys = d.getSide() == Side.BUY;
        Instrument inst = Instrument.parse(d.getInstrument());
        String status = d.getStatus() == Status.PENDING && !d.isLive(now) ? "EXPIRED" : d.getStatus().name();
        return new OfferView(d.getId(), sent, other, names.getOrDefault(other, "?"),
            d.getTeamId(), t == null ? "" : t.getAbbreviation(), t == null ? "" : t.getDisplayName(),
            inst.code(), inst.label(), sent == senderBuys, d.getPrice(), d.getQuantity(), status, d.getNote(),
            instant(d.getCreatedAt()), instant(d.getExpiresAt()), instant(d.getRespondedAt()), fair);
    }

    /** Everyone who shares at least one group with the player, with the group names. */
    public List<Person> people(Long playerId) {
        Map<Long, String> groupNames = new HashMap<>();
        List<Long> myGroups = members.findByPlayerId(playerId).stream().map(PlayoffGroupMember::getGroupId).toList();
        groups.findAllById(myGroups).forEach(g -> groupNames.put(g.getId(), g.getName()));
        Map<Long, List<String>> shared = new HashMap<>();
        for (Long gid : myGroups) {
            for (PlayoffGroupMember m : members.findByGroupId(gid)) {
                if (m.getPlayerId().equals(playerId)) continue;
                shared.computeIfAbsent(m.getPlayerId(), k -> new ArrayList<>()).add(groupNames.getOrDefault(gid, ""));
            }
        }
        Map<String, Person> sorted = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        users.findAllById(shared.keySet()).forEach(u -> {
            if (PlayoffHouseService.isHouse(u)) return;
            List<String> g = shared.get(u.getId());
            g.sort(String.CASE_INSENSITIVE_ORDER);
            sorted.put(u.getDisplayName() + "\u0000" + u.getId(), new Person(u.getId(), u.getDisplayName(), String.join(", ", g)));
        });
        return List.copyOf(sorted.values());
    }

    private boolean shareGroup(Long a, Long b) {
        Set<Long> mine = new HashSet<>();
        members.findByPlayerId(a).forEach(m -> mine.add(m.getGroupId()));
        return members.findByPlayerId(b).stream().anyMatch(m -> mine.contains(m.getGroupId()));
    }

    // ── Changes ──────────────────────────────────────────────────────────

    public OfferView send(Long fromId, Long toId, Long teamId, String instrument, Side side, Long price, Long quantity,
                          Integer hours, String note) {
        if (toId == null) throw PlayoffException.badRequest("Choose a player.");
        if (toId.equals(fromId)) throw PlayoffException.badRequest("You can't send a bid or offer to yourself.");
        if (teamId == null) throw PlayoffException.badRequest("Choose a team.");
        if (side == null) throw PlayoffException.badRequest("Choose buy or sell.");
        Instrument inst = Instrument.parse(instrument);
        if (price == null || quantity == null)
            throw PlayoffException.badRequest("Enter a price and a number of " + inst.unit(2) + ".");
        int h = hours == null ? 24 : hours;
        if (!EXPIRY_HOURS.contains(h)) throw PlayoffException.badRequest("Choose how long it stays open.");
        String cleanNote = note == null ? null : note.trim();
        if (cleanNote != null && cleanNote.isEmpty()) cleanNote = null;
        if (cleanNote != null && cleanNote.length() > MAX_NOTE)
            throw PlayoffException.badRequest("Keep the note to " + MAX_NOTE + " characters.");
        String finalNote = cleanNote;

        return market.locked(() -> {
            PlayoffSettings s = settings.get();
            if (!Boolean.TRUE.equals(s.getTradingOpen())) throw PlayoffException.badRequest("Trading is closed right now.");
            PlayoffUser to = users.findById(toId).filter(u -> !PlayoffHouseService.isHouse(u))
                .orElseThrow(() -> PlayoffException.notFound("No such player."));
            if (!shareGroup(fromId, toId))
                throw PlayoffException.badRequest("You can only send to players in one of your groups.");
            NflTeam team = teams.findById(teamId).orElseThrow(() -> PlayoffException.notFound("No such team."));
            if (team.isSettled()) throw PlayoffException.badRequest("Trading in the " + team.getShortName() + " has ended.");
            long cap = inst.cap(settings.maxValue(s));
            if (inst.isOption() && cap < 1)
                throw PlayoffException.badRequest("The " + inst.label() + " can never pay anything, so it doesn't trade.");
            if (price < 1 || price > cap) throw PlayoffException.badRequest("Price must be between 1 and " + cap + ".");
            if (quantity < 1 || quantity > PlayoffMarketService.MAX_ORDER_QUANTITY)
                throw PlayoffException.badRequest("Enter 1 to " + PlayoffMarketService.MAX_ORDER_QUANTITY + " " + inst.unit(2) + ".");
            LocalDateTime now = LocalDateTime.now();
            if (offers.countByFromIdAndStatusAndExpiresAtAfter(fromId, Status.PENDING, now) >= MAX_PENDING_SENT)
                throw PlayoffException.badRequest("You can have up to " + MAX_PENDING_SENT
                    + " direct bids and offers waiting. Cancel one first.");

            PlayoffDirectOffer d = new PlayoffDirectOffer();
            d.setFromId(fromId);
            d.setToId(toId);
            d.setTeamId(teamId);
            d.setInstrument(inst.code());
            d.setSide(side);
            d.setPrice(price);
            d.setQuantity(quantity);
            d.setStatus(Status.PENDING);
            d.setNote(finalNote);
            d.setCreatedAt(now);
            d.setExpiresAt(now.plusHours(h));

            long shortfall = market.shortfallInLock(fromId, PlayoffMarketService.asOrder(d));
            if (shortfall > 0)
                throw PlayoffException.badRequest("Not enough points. This needs " + shortfall
                    + " more points than you have available.");
            d = offers.save(d);

            String from = users.findById(fromId).map(PlayoffUser::getDisplayName).orElse("A player");
            String what = what(team, inst, quantity);
            String title = side == Side.BUY
                ? from + " wants to buy " + what + " from you at " + PlayoffNotifyService.pts(price)
                : from + " wants to sell you " + what + " at " + PlayoffNotifyService.pts(price);
            String body = "Total " + PlayoffNotifyService.pts(price * quantity) + " points. Accept or decline on Direct Offers. "
                + "It expires in " + (h == 1 ? "1 hour" : h + " hours") + "."
                + (finalNote == null ? "" : " Note: " + finalNote);
            notify.notify(toId, Event.DIRECT, title, body, "/teamexchange/direct");
            return view(d, fromId, team, Map.of(toId, to.getDisplayName()), now, null);
        });
    }

    /** The recipient takes it: the whole thing trades at its price. */
    public String accept(Long playerId, Long offerId) {
        return market.locked(() -> {
            LocalDateTime now = LocalDateTime.now();
            PlayoffDirectOffer d = mine(offerId, playerId, false);
            requireLive(d, now);
            if (!shareGroup(d.getFromId(), d.getToId()))
                throw PlayoffException.badRequest("You no longer share a group with this player, so it can't trade.");
            d.setStatus(Status.ACCEPTED);
            d.setRespondedAt(now);
            offers.saveAndFlush(d);
            market.tradeDirectInLock(d);

            NflTeam team = teams.findById(d.getTeamId()).orElseThrow();
            Instrument inst = Instrument.parse(d.getInstrument());
            String who = users.findById(playerId).map(PlayoffUser::getDisplayName).orElse("A player");
            String what = what(team, inst, d.getQuantity());
            boolean senderBuys = d.getSide() == Side.BUY;
            notify.notify(d.getFromId(), Event.DIRECT,
                who + " accepted: you " + (senderBuys ? "bought " : "sold ") + what + " at " + PlayoffNotifyService.pts(d.getPrice()),
                "Your direct " + (senderBuys ? "bid" : "offer") + " traded. Total "
                    + PlayoffNotifyService.pts(d.getPrice() * d.getQuantity()) + " points.",
                "/teamexchange/portfolio");
            return "Done. You " + (senderBuys ? "sold " : "bought ") + what + " at " + PlayoffNotifyService.pts(d.getPrice()) + ".";
        });
    }

    public void decline(Long playerId, Long offerId) {
        market.locked(() -> {
            LocalDateTime now = LocalDateTime.now();
            PlayoffDirectOffer d = mine(offerId, playerId, false);
            requireLive(d, now);
            d.setStatus(Status.DECLINED);
            d.setRespondedAt(now);
            offers.save(d);
            NflTeam team = teams.findById(d.getTeamId()).orElse(null);
            String who = users.findById(playerId).map(PlayoffUser::getDisplayName).orElse("A player");
            if (team != null) {
                notify.notify(d.getFromId(), Event.DIRECT,
                    who + " declined your direct " + (d.getSide() == Side.BUY ? "bid" : "offer"),
                    "For " + what(team, Instrument.parse(d.getInstrument()), d.getQuantity()) + " at "
                        + PlayoffNotifyService.pts(d.getPrice()) + ". Your points for it are free again.",
                    "/teamexchange/direct");
            }
            return null;
        });
    }

    public void cancel(Long playerId, Long offerId) {
        market.locked(() -> {
            LocalDateTime now = LocalDateTime.now();
            PlayoffDirectOffer d = mine(offerId, playerId, true);
            requireLive(d, now);
            d.setStatus(Status.CANCELLED);
            d.setRespondedAt(now);
            offers.save(d);
            return null;
        });
    }

    // ── Helpers ──────────────────────────────────────────────────────────

    /** The offer, if the player sent it (sent=true) or received it (sent=false). Otherwise 404. */
    private PlayoffDirectOffer mine(Long offerId, Long playerId, boolean sent) {
        return offers.findById(offerId)
            .filter(d -> (sent ? d.getFromId() : d.getToId()).equals(playerId))
            .orElseThrow(() -> PlayoffException.notFound("No such bid or offer."));
    }

    private static void requireLive(PlayoffDirectOffer d, LocalDateTime now) {
        if (d.getStatus() != Status.PENDING) throw PlayoffException.badRequest("That's no longer open.");
        if (!d.isLive(now)) throw PlayoffException.badRequest("That has expired.");
    }

    private static String what(NflTeam team, Instrument inst, long qty) {
        return PlayoffNotifyService.pts(qty) + " " + team.getAbbreviation() + " "
            + (inst.isShares() ? inst.unit(qty) : inst.label() + (qty == 1 ? "" : "s"));
    }

    private static Instant instant(LocalDateTime t) {
        return t == null ? null : t.atZone(ZoneId.systemDefault()).toInstant();
    }
}
