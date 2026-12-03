package com.home.playoffs;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface PlayoffPriceMarkRepository extends JpaRepository<PlayoffPriceMark, Long> {

    Optional<PlayoffPriceMark> findByPlayerIdAndTeamId(Long playerId, Long teamId);
}
