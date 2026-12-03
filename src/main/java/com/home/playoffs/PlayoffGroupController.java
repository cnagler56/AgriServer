package com.home.playoffs;

import java.util.List;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.home.playoffs.PlayoffGroupService.GroupDetail;
import com.home.playoffs.PlayoffGroupService.GroupSummary;
import com.home.playoffs.PlayoffGroupService.PlayerResult;

/** Groups of friends with their own leaderboard. Every endpoint needs a signed-in player. */
@RestController
@RequestMapping("/playoffs")
public class PlayoffGroupController {

    private final PlayoffAuthService auth;
    private final PlayoffGroupService groups;

    public PlayoffGroupController(PlayoffAuthService auth, PlayoffGroupService groups) {
        this.auth = auth;
        this.groups = groups;
    }

    public record CreateRequest(String name) {}

    public record JoinRequest(String code) {}

    public record AddRequest(Long playerId) {}

    /** groupId null: the everyone leaderboard. */
    public record DefaultRequest(Long groupId) {}

    @GetMapping("/groups")
    public List<GroupSummary> mine(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token) {
        return groups.myGroups(auth.requirePlayer(token).getId());
    }

    @PostMapping("/groups")
    public GroupSummary create(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                               @RequestBody CreateRequest req) {
        return groups.create(auth.requirePlayer(token).getId(), req.name());
    }

    @PostMapping("/groups/join")
    public GroupSummary join(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                             @RequestBody JoinRequest req) {
        return groups.join(auth.requirePlayer(token).getId(), req.code());
    }

    @GetMapping("/groups/{groupId}")
    public GroupDetail detail(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                              @PathVariable Long groupId) {
        return groups.detail(auth.requirePlayer(token).getId(), groupId);
    }

    @PostMapping("/groups/{groupId}/members")
    public GroupDetail add(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                           @PathVariable Long groupId, @RequestBody AddRequest req) {
        return groups.add(auth.requirePlayer(token).getId(), groupId, req.playerId());
    }

    /** The owner takes back an invitation that hasn't been answered. */
    @DeleteMapping("/groups/{groupId}/invites/{playerId}")
    public GroupDetail cancelInvite(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                                    @PathVariable Long groupId, @PathVariable Long playerId) {
        return groups.cancelInvite(auth.requirePlayer(token).getId(), groupId, playerId);
    }

    /** Invitations waiting for the signed-in player's answer. */
    @GetMapping("/groups/invites")
    public List<PlayoffGroupService.InviteView> invites(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token) {
        return groups.myInvites(auth.requirePlayer(token).getId());
    }

    @PostMapping("/groups/invites/{inviteId}/accept")
    public PlayoffGroupService.AcceptResult accept(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                                                   @PathVariable Long inviteId) {
        return groups.acceptInvite(auth.requirePlayer(token).getId(), inviteId);
    }

    @PostMapping("/groups/invites/{inviteId}/decline")
    public ResponseEntity<Void> decline(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                                        @PathVariable Long inviteId) {
        groups.declineInvite(auth.requirePlayer(token).getId(), inviteId);
        return ResponseEntity.noContent().build();
    }

    /** Choose which leaderboard opens first. */
    @PutMapping("/groups/default")
    public List<GroupSummary> setDefault(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                                         @RequestBody DefaultRequest req) {
        return groups.setDefault(auth.requirePlayer(token).getId(), req.groupId());
    }

    /** Remove a member (owner), or yourself (leave the group). */
    @DeleteMapping("/groups/{groupId}/members/{playerId}")
    public ResponseEntity<Void> remove(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                                       @PathVariable Long groupId, @PathVariable Long playerId) {
        groups.remove(auth.requirePlayer(token).getId(), groupId, playerId);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/groups/{groupId}")
    public ResponseEntity<Void> delete(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                                       @PathVariable Long groupId) {
        groups.delete(auth.requirePlayer(token).getId(), groupId);
        return ResponseEntity.noContent().build();
    }

    /** Find players by display name, to add to a group. */
    @GetMapping("/players/search")
    public List<PlayerResult> search(@CookieValue(name = PlayoffAuthController.COOKIE_NAME, required = false) String token,
                                     @RequestParam(defaultValue = "") String q) {
        auth.requirePlayer(token);
        return groups.search(q);
    }
}
