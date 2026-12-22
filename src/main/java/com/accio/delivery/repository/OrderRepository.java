package com.accio.delivery.repository;

import com.accio.delivery.domain.Order;
import com.accio.delivery.domain.OrderStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface OrderRepository extends JpaRepository<Order, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM Order o WHERE o.id = :id")
    Optional<Order> findByIdForUpdate(@Param("id") String id);

    Optional<Order> findByCustomerIdAndIdempotencyKey(String customerId, String idempotencyKey);

    List<Order> findByCustomerIdOrderByPlacedAtDesc(String customerId);

    List<Order> findByRestaurantIdInOrderByPlacedAtDesc(Collection<String> restaurantIds);

    List<Order> findByRiderIdOrderByPlacedAtDesc(String riderId);

    List<Order> findByRiderIdAndStatusIn(String riderId, Collection<OrderStatus> statuses);

    List<Order> findByStatusAndRiderIdIsNull(OrderStatus status);

    List<Order> findByStatusNotInOrderByPlacedAtDesc(Collection<OrderStatus> terminalStatuses);
}
