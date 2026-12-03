package com.home.playoffs;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public interface PlayoffNotificationRepository extends JpaRepository<PlayoffNotification, Long> {

    List<PlayoffNotification> findTop100ByPlayerIdOrderByIdDesc(Long playerId);

    long countByPlayerIdAndReadAtIsNull(Long playerId);

    @Modifying
    @Transactional
    @Query("UPDATE PlayoffNotification n SET n.readAt = :now WHERE n.playerId = :playerId AND n.readAt IS NULL")
    int markAllRead(@Param("playerId") Long playerId, @Param("now") LocalDateTime now);
}
