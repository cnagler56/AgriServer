package com.home.playoffs;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import jakarta.transaction.Transactional;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import com.home.playoffs.PlayoffViews.LeaderRow;

/**
 * Groups: friends ranked on their own leaderboard. Rules:
 *   - Any player can create a group and becomes its owner (and first member).
 *   - The owner invites players by name (they join once they accept), or
 *     anyone with the join code joins straight away.
 *   - Only members can see a group or its leaderboard.
 *   - Members can leave; the owner can remove members or delete the group
 *     (the owner can't leave their own group, only delete it).
 * Groups never change points or trading.
 */
@Service
public class PlayoffGroupService {

    static final int MAX_MEMBERS = 100;
    static final int MAX_OWNED_GROUPS = 20;
    private static final int MAX_NAME = 40;
    /** No 0/O or 1/I/L, so codes are easy to read out loud. */
    private static final String CODE_CHARS = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
    private static final int CODE_LENGTH = 6;

    private final PlayoffGroupRepository groups;
    private final PlayoffGroupMemberRepository members;
    private final PlayoffUserRepository users;
    private final PlayoffMarketService market;
    private final PlayoffGroupInviteRepository invites;
    private final PlayoffNotifyService notify;
    private final SecureRandom random = new SecureRandom();

    public PlayoffGroupService(PlayoffGroupRepository groups, PlayoffGroupMemberRepository members,
                               PlayoffUserRepository users, PlayoffMarketService market,
                               PlayoffGroupInviteRepository invites, PlayoffNotifyService notify) {
        this.invites = invites;
        this.notify = notify;
        this.groups = groups;
        this.members = members;
        this.users = users;
        this.market = market;
    }

    /** A group as its members see it. joinCode is shown to every member so anyone can invite. defaultBoard: it's the viewer's default leaderboard. */
    public record GroupSummary(long id, String name, String joinCode, boolean owner, String ownerName, long memberCount,
                               boolean defaultBoard) {}

    /** An invitation waiting for the player's answer. */
    public record InviteView(long id, long groupId, String groupName, String invitedByName, long memberCount, java.time.Instant createdAt) {}

    /** What accepting gives back: the group, so the page can offer to make it the default. */
    public record AcceptResult(GroupSummary group) {}

    public record Member(long playerId, String displayName, boolean owner, boolean you) {}

    /** invited: players the owner invited who haven't answered yet. */
    public record GroupDetail(GroupSummary group, List<Member> members, List<PlayerResult> invited, List<LeaderRow> leaderboard) {}

    public record PlayerResult(long playerId, String displayName) {}

    public List<GroupSummary> myGroups(Long playerId) {
        List<Long> ids = members.findByPlayerId(playerId).stream().map(PlayoffGroupMember::getGroupId).toList();
        return groups.findAllById(ids).stream()
            .map(g -> summary(g, playerId))
            .sorted(Comparator.comparing(GroupSummary::name, String.CASE_INSENSITIVE_ORDER))
            .toList();
    }

    @Transactional
    public GroupSummary create(Long playerId, String name) {
        String clean = name == null ? "" : name.trim();
        if (clean.isEmpty() || clean.length() > MAX_NAME)
            throw PlayoffException.badRequest("Group name must be 1 to " + MAX_NAME + " characters.");
        if (groups.countByOwnerId(playerId) >= MAX_OWNED_GROUPS)
            throw PlayoffException.badRequest("You can own up to " + MAX_OWNED_GROUPS + " groups.");
        PlayoffGroup g = new PlayoffGroup();
        g.setName(clean);
        g.setOwnerId(playerId);
        g.setJoinCode(newCode());
        g.setCreatedAt(LocalDateTime.now());
        g = groups.save(g);
        addMember(g.getId(), playerId);
        return summary(g, playerId);
    }

    public GroupDetail detail(Long playerId, Long groupId) {
        PlayoffGroup g = memberGroup(playerId, groupId);
        List<PlayoffGroupMember> rows = members.findByGroupId(groupId);
        Set<Long> ids = rows.stream().map(PlayoffGroupMember::getPlayerId).collect(Collectors.toSet());
        Map<Long, String> names = new HashMap<>();
        users.findAllById(ids).forEach(u -> names.put(u.getId(), u.getDisplayName()));
        List<Member> list = ids.stream()
            .map(id -> new Member(id, names.getOrDefault(id, "?"), id.equals(g.getOwnerId()), id.equals(playerId)))
            .sorted(Comparator.comparing(Member::displayName, String.CASE_INSENSITIVE_ORDER))
            .toList();
        List<PlayoffGroupInvite> open = invites.findByGroupIdAndStatus(groupId, PlayoffGroupInvite.Status.PENDING);
        Map<Long, String> invitedNames = new HashMap<>();
        users.findAllById(open.stream().map(PlayoffGroupInvite::getPlayerId).toList())
            .forEach(u -> invitedNames.put(u.getId(), u.getDisplayName()));
        List<PlayerResult> invited = open.stream()
            .map(i -> new PlayerResult(i.getPlayerId(), invitedNames.getOrDefault(i.getPlayerId(), "?")))
            .sorted(Comparator.comparing(PlayerResult::displayName, String.CASE_INSENSITIVE_ORDER))
            .toList();
        return new GroupDetail(summary(g, playerId), list, invited, market.leaderboard(playerId, ids));
    }

    /** The owner invites a player. They join once they accept. */
    @Transactional
    public GroupDetail add(Long playerId, Long groupId, Long newMemberId) {
        PlayoffGroup g = ownedGroup(playerId, groupId);
        PlayoffUser u = users.findById(newMemberId == null ? -1 : newMemberId)
            .filter(x -> !PlayoffHouseService.isHouse(x))
            .orElseThrow(() -> PlayoffException.notFound("No such player."));
        if (members.findByGroupIdAndPlayerId(g.getId(), u.getId()).isPresent())
            throw PlayoffException.badRequest(u.getDisplayName() + " is already in this group.");
        if (invites.findFirstByGroupIdAndPlayerIdAndStatus(g.getId(), u.getId(), PlayoffGroupInvite.Status.PENDING).isPresent())
            throw PlayoffException.badRequest(u.getDisplayName() + " has already been invited.");
        if (members.countByGroupId(g.getId()) >= MAX_MEMBERS)
            throw PlayoffException.badRequest("A group can have up to " + MAX_MEMBERS + " players.");
        PlayoffGroupInvite i = new PlayoffGroupInvite();
        i.setGroupId(g.getId());
        i.setPlayerId(u.getId());
        i.setInvitedBy(playerId);
        i.setStatus(PlayoffGroupInvite.Status.PENDING);
        i.setCreatedAt(LocalDateTime.now());
        invites.save(i);
        String owner = users.findById(playerId).map(PlayoffUser::getDisplayName).orElse("A player");
        notify.notify(u.getId(), PlayoffNotification.Event.GROUP, owner + " invited you to " + g.getName(),
            "Join the group to see its leaderboard and trade directly with its players. Accept or decline on Team Exchange.",
            "/teamexchange/leaderboard");
        return detail(playerId, groupId);
    }

    /** The owner takes back an invitation that hasn't been answered. */
    @Transactional
    public GroupDetail cancelInvite(Long playerId, Long groupId, Long invitedId) {
        ownedGroup(playerId, groupId);
        PlayoffGroupInvite i = invites.findFirstByGroupIdAndPlayerIdAndStatus(groupId, invitedId, PlayoffGroupInvite.Status.PENDING)
            .orElseThrow(() -> PlayoffException.notFound("That player has no open invitation."));
        i.setStatus(PlayoffGroupInvite.Status.CANCELLED);
        i.setRespondedAt(LocalDateTime.now());
        invites.save(i);
        return detail(playerId, groupId);
    }

    /** Invitations waiting for this player's answer, oldest first. */
    public List<InviteView> myInvites(Long playerId) {
        List<PlayoffGroupInvite> open = invites.findByPlayerIdAndStatusOrderByIdAsc(playerId, PlayoffGroupInvite.Status.PENDING);
        if (open.isEmpty()) return List.of();
        Map<Long, PlayoffGroup> byId = new HashMap<>();
        groups.findAllById(open.stream().map(PlayoffGroupInvite::getGroupId).toList()).forEach(x -> byId.put(x.getId(), x));
        Map<Long, String> names = new HashMap<>();
        users.findAllById(open.stream().map(PlayoffGroupInvite::getInvitedBy).toList()).forEach(u -> names.put(u.getId(), u.getDisplayName()));
        return open.stream()
            .filter(i -> byId.containsKey(i.getGroupId()))
            .map(i -> new InviteView(i.getId(), i.getGroupId(), byId.get(i.getGroupId()).getName(),
                names.getOrDefault(i.getInvitedBy(), "?"), members.countByGroupId(i.getGroupId()),
                i.getCreatedAt() == null ? null : i.getCreatedAt().atZone(java.time.ZoneId.systemDefault()).toInstant()))
            .toList();
    }

    @Transactional
    public AcceptResult acceptInvite(Long playerId, Long inviteId) {
        PlayoffGroupInvite i = openInvite(playerId, inviteId);
        PlayoffGroup g = groups.findById(i.getGroupId()).orElseThrow(() -> PlayoffException.notFound("That group no longer exists."));
        if (members.findByGroupIdAndPlayerId(g.getId(), playerId).isEmpty()) addMember(g.getId(), playerId);
        i.setStatus(PlayoffGroupInvite.Status.ACCEPTED);
        i.setRespondedAt(LocalDateTime.now());
        invites.save(i);
        String who = users.findById(playerId).map(PlayoffUser::getDisplayName).orElse("A player");
        notify.notify(i.getInvitedBy(), PlayoffNotification.Event.GROUP, who + " joined " + g.getName(),
            who + " accepted your invitation.", "/teamexchange/leaderboard");
        return new AcceptResult(summary(g, playerId));
    }

    @Transactional
    public void declineInvite(Long playerId, Long inviteId) {
        PlayoffGroupInvite i = openInvite(playerId, inviteId);
        i.setStatus(PlayoffGroupInvite.Status.DECLINED);
        i.setRespondedAt(LocalDateTime.now());
        invites.save(i);
    }

    /** Make a group the player's default leaderboard, or null for everyone. They must be in the group. */
    @Transactional
    public List<GroupSummary> setDefault(Long playerId, Long groupId) {
        if (groupId != null) memberGroup(playerId, groupId);
        PlayoffUser u = users.findById(playerId).orElseThrow(() -> PlayoffException.notFound("No such player."));
        u.setDefaultGroupId(groupId);
        users.save(u);
        return myGroups(playerId);
    }

    private PlayoffGroupInvite openInvite(Long playerId, Long inviteId) {
        PlayoffGroupInvite i = invites.findById(inviteId == null ? -1 : inviteId)
            .filter(x -> x.getPlayerId().equals(playerId))
            .orElseThrow(() -> PlayoffException.notFound("No such invitation."));
        if (i.getStatus() != PlayoffGroupInvite.Status.PENDING) throw PlayoffException.badRequest("You've already answered that invitation.");
        return i;
    }

    /** Join with a code someone shared. */
    @Transactional
    public GroupSummary join(Long playerId, String code) {
        String clean = code == null ? "" : code.trim().toUpperCase();
        PlayoffGroup g = groups.findByJoinCode(clean)
            .orElseThrow(() -> PlayoffException.notFound("No group has that code. Check it and try again."));
        if (members.findByGroupIdAndPlayerId(g.getId(), playerId).isPresent())
            throw PlayoffException.badRequest("You're already in " + g.getName() + ".");
        addMember(g.getId(), playerId);
        return summary(g, playerId);
    }

    /** The owner removes someone, or a member removes themselves (leaves). */
    @Transactional
    public void remove(Long playerId, Long groupId, Long memberId) {
        PlayoffGroup g = memberGroup(playerId, groupId);
        boolean self = playerId.equals(memberId);
        if (!self && !playerId.equals(g.getOwnerId()))
            throw new PlayoffException(HttpStatus.FORBIDDEN, "Only the group's owner can remove other players.");
        if (memberId.equals(g.getOwnerId()))
            throw PlayoffException.badRequest("The owner can't leave their own group. Delete the group instead.");
        PlayoffGroupMember m = members.findByGroupIdAndPlayerId(groupId, memberId)
            .orElseThrow(() -> PlayoffException.notFound("That player isn't in this group."));
        members.delete(m);
    }

    /** The owner deletes the group. Points and trades are untouched. */
    @Transactional
    public void delete(Long playerId, Long groupId) {
        PlayoffGroup g = ownedGroup(playerId, groupId);
        members.deleteAll(members.findByGroupId(g.getId()));
        invites.deleteAll(invites.findByGroupId(g.getId()));
        groups.delete(g);
    }

    /** Players whose display name contains the text (at least 2 characters). */
    public List<PlayerResult> search(String text) {
        String q = text == null ? "" : text.trim();
        if (q.length() < 2) return List.of();
        return users.findTop20ByDisplayNameContainingIgnoreCaseOrderByDisplayNameAsc(q).stream()
            .filter(u -> !PlayoffHouseService.isHouse(u))
            .map(u -> new PlayerResult(u.getId(), u.getDisplayName()))
            .toList();
    }

    // ── Helpers ──────────────────────────────────────────────────────────

    private void addMember(Long groupId, Long playerId) {
        if (members.countByGroupId(groupId) >= MAX_MEMBERS)
            throw PlayoffException.badRequest("A group can have up to " + MAX_MEMBERS + " players.");
        PlayoffGroupMember m = new PlayoffGroupMember();
        m.setGroupId(groupId);
        m.setPlayerId(playerId);
        m.setJoinedAt(LocalDateTime.now());
        members.save(m);
    }

    /** The group, if the player is in it. Otherwise 404, so non-members can't tell it exists. */
    private PlayoffGroup memberGroup(Long playerId, Long groupId) {
        PlayoffGroup g = groups.findById(groupId).orElseThrow(() -> PlayoffException.notFound("No such group."));
        if (members.findByGroupIdAndPlayerId(groupId, playerId).isEmpty()) throw PlayoffException.notFound("No such group.");
        return g;
    }

    private PlayoffGroup ownedGroup(Long playerId, Long groupId) {
        PlayoffGroup g = memberGroup(playerId, groupId);
        if (!playerId.equals(g.getOwnerId()))
            throw new PlayoffException(HttpStatus.FORBIDDEN, "Only the group's owner can do that.");
        return g;
    }

    private GroupSummary summary(PlayoffGroup g, Long viewerId) {
        String ownerName = users.findById(g.getOwnerId()).map(PlayoffUser::getDisplayName).orElse("?");
        Long dflt = users.findById(viewerId).map(PlayoffUser::getDefaultGroupId).orElse(null);
        return new GroupSummary(g.getId(), g.getName(), g.getJoinCode(), viewerId.equals(g.getOwnerId()),
            ownerName, members.countByGroupId(g.getId()), g.getId().equals(dflt));
    }

    private String newCode() {
        for (int attempt = 0; attempt < 20; attempt++) {
            StringBuilder sb = new StringBuilder(CODE_LENGTH);
            for (int i = 0; i < CODE_LENGTH; i++) sb.append(CODE_CHARS.charAt(random.nextInt(CODE_CHARS.length())));
            String code = sb.toString();
            if (groups.findByJoinCode(code).isEmpty()) return code;
        }
        throw new IllegalStateException("Couldn't make a unique group code");
    }
}
