package com.home.playoffs;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

@Repository
public interface PlayoffTradeRepository extends JpaRepository<PlayoffTrade, Long> {

    List<PlayoffTrade> findTop25ByTeamIdAndInstrumentOrderByIdDesc(Long teamId, String instrument);

    boolean existsByTeamId(Long teamId);

    /** Every trade a player was on either side of, oldest first (for their average prices). */
    List<PlayoffTrade> findByBuyerIdOrSellerIdOrderByIdAsc(Long buyerId, Long sellerId);

    /** The most recent trade in each team's shares and each of its options. */
    @Query("SELECT t FROM PlayoffTrade t WHERE t.id IN (SELECT MAX(t2.id) FROM PlayoffTrade t2 GROUP BY t2.teamId, t2.instrument)")
    List<PlayoffTrade> findLatestPerBook();
}
