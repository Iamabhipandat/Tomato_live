package com.example.tomato_live.rider.repository;

import com.example.tomato_live.rider.entity.RiderProfile;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface RiderProfileRepository extends JpaRepository<RiderProfile, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM RiderProfile r WHERE r.riderId = :riderId")
    Optional<RiderProfile> findByIdForUpdate(@Param("riderId") String riderId);

    List<RiderProfile> findByOnlineTrue();

    long countByOnlineTrue();

    @Query("SELECT COUNT(r) FROM RiderProfile r WHERE r.online = true AND r.activeOrders < r.capacity")
    long countAvailableRiders();

    @Query("SELECT COALESCE(SUM(r.capacity), 0) FROM RiderProfile r WHERE r.online = true")
    long sumOnlineCapacity();

    @Query("SELECT COALESCE(SUM(r.activeOrders), 0) FROM RiderProfile r WHERE r.online = true")
    long sumOnlineActiveOrders();

    @Modifying
    @Query("UPDATE RiderProfile r SET r.online = false WHERE r.online = true AND r.lastSeenAt < :cutoff")
    int markOfflineBefore(@Param("cutoff") LocalDateTime cutoff);
}
