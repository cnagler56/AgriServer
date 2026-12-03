package com.home.playoffs;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface PlayoffOrderRepository extends JpaRepository<PlayoffOrder, Long> {

    List<PlayoffOrder> findByStatus(PlayoffOrder.Status status);

    boolean existsByTeamId(Long teamId);

    List<PlayoffOrder> findByTeamIdAndStatus(Long teamId, PlayoffOrder.Status status);

    List<PlayoffOrder> findByPlayerIdAndStatus(Long playerId, PlayoffOrder.Status status);

    List<PlayoffOrder> findByPlayerIdAndTeamIdAndStatus(Long playerId, Long teamId, PlayoffOrder.Status status);

    List<PlayoffOrder> findByTeamIdAndInstrumentAndStatus(Long teamId, String instrument, PlayoffOrder.Status status);

    List<PlayoffOrder> findByPlayerIdAndTeamIdAndInstrumentAndStatus(Long playerId, Long teamId, String instrument,
                                                                     PlayoffOrder.Status status);
}
