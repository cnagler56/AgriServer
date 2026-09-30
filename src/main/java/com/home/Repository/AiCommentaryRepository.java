package com.home.Repository;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.home.Domain.AiCommentary;

@Repository
public interface AiCommentaryRepository extends JpaRepository<AiCommentary, Long> {
	Optional<AiCommentary> findByCacheKey(String cacheKey);
}
