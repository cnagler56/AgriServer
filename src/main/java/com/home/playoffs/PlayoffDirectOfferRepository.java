package com.home.playoffs;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface PlayoffDirectOfferRepository extends JpaRepository<PlayoffDirectOffer, Long> {

    /** A sender's live offers: the ones their points are held for. */
    List<PlayoffDirectOffer> findByFromIdAndStatusAndExpiresAtAfter(Long fromId, PlayoffDirectOffer.Status status,
                                                                    LocalDateTime now);

    long countByFromIdAndStatusAndExpiresAtAfter(Long fromId, PlayoffDirectOffer.Status status, LocalDateTime now);

    List<PlayoffDirectOffer> findByTeamIdAndStatus(Long teamId, PlayoffDirectOffer.Status status);

    List<PlayoffDirectOffer> findTop60ByFromIdOrToIdOrderByIdDesc(Long fromId, Long toId);
}
