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
 *   - The owner adds players by name, or anyone with the join code joins.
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
    private final SecureRandom random = new SecureRandom();

    public PlayoffGroupService(PlayoffGroupRepository groups, PlayoffGroupMemberRepository members,
                               PlayoffUserRepository users, PlayoffMarketService market) {
        this.groups = groups;
        this.members = members;
        this.users = users;
        this.market = market;
    }

    /** A group as its members see it. joinCode is shown to every member so anyone can invite. */
    public record GroupSummary(long id, String name, String joinCode, boolean owner, String ownerName, long memberCount) {}

    public record Member(long playerId, String displayName, boolean owner, boolean you) {}

    public record GroupDetail(GroupSummary group, List<Member> members, List<LeaderRow> leaderboard) {}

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
        return new GroupDetail(summary(g, playerId), list, market.leaderboard(playerId, ids));
    }

    /** The owner adds a player. */
    @Transactional
    public GroupDetail add(Long playerId, Long groupId, Long newMemberId) {
        PlayoffGroup g = ownedGroup(playerId, groupId);
        PlayoffUser u = users.findById(newMemberId == null ? -1 : newMemberId)
            .filter(x -> !PlayoffHouseService.isHouse(x))
            .orElseThrow(() -> PlayoffException.notFound("No such player."));
        if (members.findByGroupIdAndPlayerId(g.getId(), u.getId()).isPresent())
            throw PlayoffException.badRequest(u.getDisplayName() + " is already in this group.");
        addMember(g.getId(), u.getId());
        return detail(playerId, groupId);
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
        return new GroupSummary(g.getId(), g.getName(), g.getJoinCode(), viewerId.equals(g.getOwnerId()),
            ownerName, members.countByGroupId(g.getId()));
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
