package com.home.playoffs;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface NflTeamRepository extends JpaRepository<NflTeam, Long> {
}
