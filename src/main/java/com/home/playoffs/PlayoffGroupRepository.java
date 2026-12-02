package com.home.playoffs;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface PlayoffGroupRepository extends JpaRepository<PlayoffGroup, Long> {

    Optional<PlayoffGroup> findByJoinCode(String joinCode);

    long countByOwnerId(Long ownerId);
}
