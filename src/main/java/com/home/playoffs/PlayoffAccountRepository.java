package com.home.playoffs;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface PlayoffAccountRepository extends JpaRepository<PlayoffAccount, Long> {
}
