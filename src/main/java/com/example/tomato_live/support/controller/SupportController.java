package com.example.tomato_live.support.controller;

import com.example.tomato_live.auth.security.UserPrincipal;
import com.example.tomato_live.support.dto.SupportAskRequest;
import com.example.tomato_live.support.service.AiSupportService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/support")
public class SupportController {

    private final AiSupportService aiSupportService;

    public SupportController(AiSupportService aiSupportService) {
        this.aiSupportService = aiSupportService;
    }

    @PostMapping("/ask")
    public ResponseEntity<Map<String, Object>> ask(
            @Valid @RequestBody SupportAskRequest request,
            Authentication authentication
    ) {
        UserPrincipal principal = (UserPrincipal) authentication.getPrincipal();
        return ResponseEntity.ok(aiSupportService.ask(request.orderId(), request.question(), principal));
    }
}
