package com.example.tomato_live.dispatch.repository;

import com.example.tomato_live.dispatch.entity.DispatchOutbox;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface DispatchOutboxRepository extends JpaRepository<DispatchOutbox, String> {
    List<DispatchOutbox> findTop100ByStatusOrderByCreatedAtAsc(String status);
}
