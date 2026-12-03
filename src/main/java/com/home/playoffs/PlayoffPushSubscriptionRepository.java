package com.home.playoffs;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface PlayoffPushSubscriptionRepository extends JpaRepository<PlayoffPushSubscription, Long> {

    List<PlayoffPushSubscription> findByPlayerId(Long playerId);

    Optional<PlayoffPushSubscription> findByEndpoint(String endpoint);
}
