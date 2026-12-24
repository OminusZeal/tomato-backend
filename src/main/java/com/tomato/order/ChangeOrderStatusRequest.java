package com.tomato.order;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.constraints.NotBlank;

public record ChangeOrderStatusRequest(

        @NotBlank
        @JsonAlias({"new_status", "newStatus"})
        String status

) {}