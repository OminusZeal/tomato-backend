package com.tomato.rider;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.constraints.NotNull;

public record RiderLocationRequest(

        @NotNull
        @JsonAlias("latitude")
        Double lat,

        @NotNull
        @JsonAlias("longitude")
        Double lng

) {}