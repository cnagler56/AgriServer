package com.home.playoffs;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface PlayoffPositionRepository extends JpaRepository<PlayoffPosition, Long> {

    Optional<PlayoffPosition> findByPlayerIdAndTeamIdAndInstrument(Long playerId, Long teamId, String instrument);

    List<PlayoffPosition> findByPlayerId(Long playerId);

    List<PlayoffPosition> findByTeamId(Long teamId);
}
