package com.home.playoffs;

import java.time.LocalDateTime;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface PlayoffPasswordResetRepository extends JpaRepository<PlayoffPasswordReset, Long> {

    Optional<PlayoffPasswordReset> findByTokenHash(String tokenHash);

    @Modifying
    @Query("DELETE FROM PlayoffPasswordReset r WHERE r.playerId = :playerId")
    int deleteByPlayerId(@Param("playerId") Long playerId);

    @Modifying
    @Query("DELETE FROM PlayoffPasswordReset r WHERE r.expiresAt < :now")
    int deleteExpiredBefore(@Param("now") LocalDateTime now);
}
