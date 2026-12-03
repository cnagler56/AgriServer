package com.home.playoffs;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface PlayoffGroupInviteRepository extends JpaRepository<PlayoffGroupInvite, Long> {

    List<PlayoffGroupInvite> findByPlayerIdAndStatusOrderByIdAsc(Long playerId, PlayoffGroupInvite.Status status);

    List<PlayoffGroupInvite> findByGroupIdAndStatus(Long groupId, PlayoffGroupInvite.Status status);

    Optional<PlayoffGroupInvite> findFirstByGroupIdAndPlayerIdAndStatus(Long groupId, Long playerId,
                                                                        PlayoffGroupInvite.Status status);

    List<PlayoffGroupInvite> findByGroupId(Long groupId);
}
