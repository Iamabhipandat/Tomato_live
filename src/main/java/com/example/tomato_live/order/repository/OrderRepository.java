package com.example.tomato_live.order.repository;

import com.example.tomato_live.order.entity.Order;
import com.example.tomato_live.order.entity.OrderStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface OrderRepository extends JpaRepository<Order, String> {

    Optional<Order> findByIdempotencyKey(String idempotencyKey);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM Order o WHERE o.id = :id")
    Optional<Order> findByIdForUpdate(@Param("id") String id);

    List<Order> findByRiderIdAndStatusIn(String riderId, Collection<OrderStatus> statuses);

    List<Order> findByStatusAndRiderIdIsNull(OrderStatus status);

    long countByStatus(OrderStatus status);

    long countByStatusAndRiderIdIsNull(OrderStatus status);

    List<Order> findByStatus(OrderStatus status);

    List<Order> findByCustomerIdOrderByCreatedAtDesc(String customerId);
}
