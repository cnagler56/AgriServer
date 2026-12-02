package com.home.playoffs;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface PlayoffGroupMemberRepository extends JpaRepository<PlayoffGroupMember, Long> {

    List<PlayoffGroupMember> findByPlayerId(Long playerId);

    List<PlayoffGroupMember> findByGroupId(Long groupId);

    Optional<PlayoffGroupMember> findByGroupIdAndPlayerId(Long groupId, Long playerId);

    long countByGroupId(Long groupId);
}
