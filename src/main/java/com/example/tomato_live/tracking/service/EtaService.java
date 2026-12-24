package com.example.tomato_live.tracking.service;

import com.example.tomato_live.common.util.GeoUtils;
import com.example.tomato_live.order.entity.Order;
import com.example.tomato_live.order.entity.OrderStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class EtaService {

    private final double avgSpeedKmh;

    public EtaService(@Value("${tomato.dispatch.avg-speed-kmh:25.0}") double avgSpeedKmh) {
        this.avgSpeedKmh = avgSpeedKmh;
    }

    /**
     * Calculates ETA in seconds based on order stage:
     * - READY (assigned): rider -> restaurant + restaurant -> dropoff + 120s pickup buffer
     * - PICKED_UP: rider -> dropoff
     * - DELIVERED / CANCELLED: 0
     * - PLACED / ACCEPTED: restaurant -> dropoff + prep buffer
     */
    public Integer calculateEtaSeconds(Order order, Double riderLat, Double riderLng) {
        if (order.getStatus() == OrderStatus.DELIVERED || order.getStatus() == OrderStatus.CANCELLED) {
            return 0;
        }
        if (order.getPickupLat() == null || order.getPickupLng() == null
                || order.getDropoffLat() == null || order.getDropoffLng() == null) {
            return null;
        }

        double deliveryLegKm = GeoUtils.haversineKm(
                order.getPickupLat(), order.getPickupLng(),
                order.getDropoffLat(), order.getDropoffLng()
        );

        if (order.getStatus() == OrderStatus.PICKED_UP && riderLat != null && riderLng != null) {
            double toDropoffKm = GeoUtils.haversineKm(
                    riderLat, riderLng,
                    order.getDropoffLat(), order.getDropoffLng()
            );
            return GeoUtils.estimateEtaSeconds(toDropoffKm, avgSpeedKmh, 30);
        }

        if (riderLat != null && riderLng != null && order.getStatus() == OrderStatus.READY) {
            double toPickupKm = GeoUtils.haversineKm(
                    riderLat, riderLng,
                    order.getPickupLat(), order.getPickupLng()
            );
            return GeoUtils.estimateEtaSeconds(toPickupKm + deliveryLegKm, avgSpeedKmh, 120);
        }

        int prepBufferSeconds = order.getStatus() == OrderStatus.READY ? 180 : 600;
        return GeoUtils.estimateEtaSeconds(deliveryLegKm, avgSpeedKmh, prepBufferSeconds);
    }

    public Double distanceToTargetKm(Order order, Double riderLat, Double riderLng) {
        if (riderLat == null || riderLng == null) {
            return null;
        }
        if (order.getStatus() == OrderStatus.PICKED_UP
                && order.getDropoffLat() != null && order.getDropoffLng() != null) {
            return GeoUtils.roundKm(GeoUtils.haversineKm(
                    riderLat, riderLng, order.getDropoffLat(), order.getDropoffLng()));
        }
        if (order.getPickupLat() != null && order.getPickupLng() != null) {
            return GeoUtils.roundKm(GeoUtils.haversineKm(
                    riderLat, riderLng, order.getPickupLat(), order.getPickupLng()));
        }
        return null;
    }
}
