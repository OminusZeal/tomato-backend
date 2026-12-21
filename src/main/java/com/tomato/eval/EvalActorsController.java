package com.tomato.eval;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/eval")
@ConditionalOnProperty(name = "app.eval.enabled", havingValue = "true")
public class EvalActorsController {

    private final EvalActorsService service;

    public EvalActorsController(EvalActorsService service) {
        this.service = service;
    }

    public record Near(
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng
    ) {}

    public record EvalActorsRequest(
            @Min(0) @Max(500) int riders,
            @Min(0) @Max(200) int restaurants,
            @Min(0) @Max(500) int customers,
            @NotNull @Valid Near near,
            @JsonProperty("rider_capacity") @Min(1) @Max(20) Integer riderCapacity
    ) {}

    public record RiderActor(UUID id, String token, int capacity) {}
    public record Actor(UUID id, String token) {}

    public record EvalActorsResponse(
            List<RiderActor> riders,
            List<Actor> restaurants,
            List<Actor> customers
    ) {}

    @PostMapping("/actors")
    public EvalActorsResponse createActors(@Valid @RequestBody EvalActorsRequest request) {
        return service.seed(request);
    }
}