package com.home.playoffs;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface PlayoffSettlementRepository extends JpaRepository<PlayoffSettlement, Long> {

    List<PlayoffSettlement> findByPlayerIdOrderByIdDesc(Long playerId);
}
