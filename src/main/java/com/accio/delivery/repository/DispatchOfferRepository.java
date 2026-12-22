package com.accio.delivery.repository;

import com.accio.delivery.domain.DispatchOffer;
import com.accio.delivery.domain.OfferStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface DispatchOfferRepository extends JpaRepository<DispatchOffer, String> {

    List<DispatchOffer> findByRiderIdAndStatusAndExpiresAtAfterOrderByOfferedAtAsc(
            String riderId, OfferStatus status, Instant now);

    List<DispatchOffer> findByOrderId(String orderId);

    Optional<DispatchOffer> findByIdAndRiderId(String id, String riderId);

    boolean existsByOrderIdAndStatusAndExpiresAtAfter(String orderId, OfferStatus status, Instant now);

    List<DispatchOffer> findByStatusAndExpiresAtLessThanEqual(OfferStatus status, Instant now);

    @Modifying
    @Query("UPDATE DispatchOffer o SET o.status = :newStatus, o.respondedAt = :now " +
            "WHERE o.orderId = :orderId AND o.status = com.accio.delivery.domain.OfferStatus.PENDING AND o.id <> :exceptOfferId")
    int supersedeOtherPendingOffers(@Param("orderId") String orderId,
                                    @Param("exceptOfferId") String exceptOfferId,
                                    @Param("newStatus") OfferStatus newStatus,
                                    @Param("now") Instant now);

    @Modifying
    @Query("UPDATE DispatchOffer o SET o.status = com.accio.delivery.domain.OfferStatus.CANCELLED, o.respondedAt = :now " +
            "WHERE o.orderId = :orderId AND o.status = com.accio.delivery.domain.OfferStatus.PENDING")
    int cancelPendingOffersForOrder(@Param("orderId") String orderId, @Param("now") Instant now);

    @Modifying
    @Query("UPDATE DispatchOffer o SET o.status = com.accio.delivery.domain.OfferStatus.EXPIRED, o.respondedAt = :now " +
            "WHERE o.riderId = :riderId AND o.status = com.accio.delivery.domain.OfferStatus.PENDING")
    int expirePendingOffersForRider(@Param("riderId") String riderId, @Param("now") Instant now);
}
