package com.example.tomato_live.eval.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

public record EvalActorsRequest(
        @Min(0) @Max(500)
        int riders,

        @Min(0) @Max(200)
        int restaurants,

        @Min(0) @Max(500)
        int customers,

        @Valid
        Coords near,

        @Min(1) @Max(10)
        @JsonAlias("riderCapacity")
        Integer rider_capacity
) {
    public record Coords(double lat, double lng) {
    }
}
