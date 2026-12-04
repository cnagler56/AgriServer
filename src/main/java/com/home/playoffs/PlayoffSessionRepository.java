package com.home.playoffs;

import java.time.LocalDateTime;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface PlayoffSessionRepository extends JpaRepository<PlayoffSession, Long> {

    Optional<PlayoffSession> findByToken(String token);

    void deleteByToken(String token);

    @Modifying
    @Query("DELETE FROM PlayoffSession s WHERE s.playerId = :playerId")
    int deleteByPlayerId(@Param("playerId") Long playerId);

    @Modifying
    @Query("DELETE FROM PlayoffSession s WHERE s.expiresAt < :now")
    int deleteExpiredBefore(@Param("now") LocalDateTime now);
}
