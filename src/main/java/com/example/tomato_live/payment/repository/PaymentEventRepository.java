package com.example.tomato_live.payment.repository;

import com.example.tomato_live.payment.entity.PaymentEvent;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface PaymentEventRepository extends JpaRepository<PaymentEvent, String> {
    boolean existsByEventId(String eventId);
    Optional<PaymentEvent> findByEventId(String eventId);
}
