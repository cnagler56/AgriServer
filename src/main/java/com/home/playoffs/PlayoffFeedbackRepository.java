package com.home.playoffs;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface PlayoffFeedbackRepository extends JpaRepository<PlayoffFeedback, Long> {

    List<PlayoffFeedback> findAllByOrderByIdDesc();

    long countByPlayerIdAndCreatedAtAfter(Long playerId, LocalDateTime after);
}
