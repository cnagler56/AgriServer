package com.home.playoffs;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface PlayoffUserRepository extends JpaRepository<PlayoffUser, Long> {

    Optional<PlayoffUser> findByEmail(String email);

    boolean existsByDisplayNameIgnoreCase(String displayName);

    /** Players whose display name contains the text, for adding friends to a group. */
    java.util.List<PlayoffUser> findTop20ByDisplayNameContainingIgnoreCaseOrderByDisplayNameAsc(String text);
}
