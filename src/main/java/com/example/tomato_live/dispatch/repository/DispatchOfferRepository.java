package com.example.tomato_live.dispatch.repository;

import com.example.tomato_live.dispatch.entity.DispatchOffer;
import com.example.tomato_live.dispatch.entity.OfferStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface DispatchOfferRepository extends JpaRepository<DispatchOffer, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM DispatchOffer o WHERE o.id = :id")
    Optional<DispatchOffer> findByIdForUpdate(@Param("id") String id);

    List<DispatchOffer> findByRiderIdAndStatusAndExpiresAtAfterOrderByCreatedAtAsc(
            String riderId,
            OfferStatus status,
            LocalDateTime now
    );

    List<DispatchOffer> findByOrderIdOrderByCreatedAtAsc(String orderId);

    List<DispatchOffer> findByOrderIdAndStatusAndExpiresAtAfter(
            String orderId,
            OfferStatus status,
            LocalDateTime now
    );

    List<DispatchOffer> findByStatusAndExpiresAtLessThanEqual(
            OfferStatus status,
            LocalDateTime now
    );

    boolean existsByOrderIdAndRiderIdAndStatus(String orderId, String riderId, OfferStatus status);

    @Modifying
    @Query("UPDATE DispatchOffer o SET o.status = :newStatus, o.respondedAt = :now " +
            "WHERE o.orderId = :orderId AND o.status = 'PENDING' AND o.id <> :exceptOfferId")
    int cancelOtherPendingOffers(
            @Param("orderId") String orderId,
            @Param("exceptOfferId") String exceptOfferId,
            @Param("newStatus") OfferStatus newStatus,
            @Param("now") LocalDateTime now
    );

    @Modifying
    @Query("UPDATE DispatchOffer o SET o.status = 'CANCELLED', o.respondedAt = :now " +
            "WHERE o.orderId = :orderId AND o.status = 'PENDING'")
    int cancelAllPendingForOrder(@Param("orderId") String orderId, @Param("now") LocalDateTime now);

    long countByStatus(OfferStatus status);
}
