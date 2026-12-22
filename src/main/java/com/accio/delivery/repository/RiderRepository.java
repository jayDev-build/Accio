package com.accio.delivery.repository;

import com.accio.delivery.domain.Rider;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface RiderRepository extends JpaRepository<Rider, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM Rider r WHERE r.id = :id")
    Optional<Rider> findByIdForUpdate(@Param("id") String id);

    Optional<Rider> findByUserId(String userId);

    @Query("SELECT r FROM Rider r WHERE r.online = true AND r.lastSeenAt < :cutoff")
    List<Rider> findStaleOnlineRiders(@Param("cutoff") Instant cutoff);
}
