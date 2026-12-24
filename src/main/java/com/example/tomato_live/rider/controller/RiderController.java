package com.example.tomato_live.rider.controller;

import com.example.tomato_live.auth.security.UserPrincipal;
import com.example.tomato_live.common.exception.ApiException;
import com.example.tomato_live.dispatch.service.DispatchService;
import com.example.tomato_live.rider.dto.RiderLocationRequest;
import com.example.tomato_live.rider.service.RiderService;
import com.example.tomato_live.user.entity.UserRole;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/riders")
public class RiderController {

    private final RiderService riderService;
    private final DispatchService dispatchService;

    public RiderController(RiderService riderService, DispatchService dispatchService) {
        this.riderService = riderService;
        this.dispatchService = dispatchService;
    }

    @PostMapping("/{id}/location")
    public ResponseEntity<Map<String, Object>> updateLocation(
            @PathVariable String id,
            @Valid @RequestBody RiderLocationRequest request,
            Authentication authentication
    ) {
        assertOwnerOrAdmin(id, authentication);
        return ResponseEntity.ok(riderService.recordLocation(id, request));
    }

    @GetMapping("/{id}/offers")
    public ResponseEntity<Map<String, Object>> getOffers(
            @PathVariable String id,
            Authentication authentication
    ) {
        assertOwnerOrAdmin(id, authentication);
        return ResponseEntity.ok(dispatchService.getActiveOffersForRider(id));
    }

    @PostMapping("/{id}/offers/{offerId}/accept")
    public ResponseEntity<Map<String, Object>> acceptOffer(
            @PathVariable String id,
            @PathVariable String offerId,
            Authentication authentication
    ) {
        assertOwnerOrAdmin(id, authentication);
        return ResponseEntity.ok(dispatchService.acceptOffer(id, offerId));
    }

    @PostMapping("/{id}/offers/{offerId}/decline")
    public ResponseEntity<Map<String, Object>> declineOffer(
            @PathVariable String id,
            @PathVariable String offerId,
            Authentication authentication
    ) {
        assertOwnerOrAdmin(id, authentication);
        return ResponseEntity.ok(dispatchService.declineOffer(id, offerId));
    }

    private void assertOwnerOrAdmin(String riderId, Authentication authentication) {
        UserPrincipal principal = (UserPrincipal) authentication.getPrincipal();
        if (principal.hasRole(UserRole.ADMIN)) {
            return;
        }
        if (!principal.userIdAsString().equals(riderId)) {
            throw ApiException.forbidden("You cannot act on behalf of another rider");
        }
    }
}
