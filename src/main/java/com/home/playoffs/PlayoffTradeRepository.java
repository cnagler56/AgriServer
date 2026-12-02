package com.home.playoffs;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

@Repository
public interface PlayoffTradeRepository extends JpaRepository<PlayoffTrade, Long> {

    List<PlayoffTrade> findTop25ByTeamIdOrderByIdDesc(Long teamId);

    boolean existsByTeamId(Long teamId);

    /** The most recent trade in each team. */
    @Query("SELECT t FROM PlayoffTrade t WHERE t.id IN (SELECT MAX(t2.id) FROM PlayoffTrade t2 GROUP BY t2.teamId)")
    List<PlayoffTrade> findLatestPerTeam();
}
