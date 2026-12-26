package com.tomato.rider;

import com.tomato.common.ApiException;
import com.tomato.order.OrderResponse;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/riders")
@PreAuthorize("hasRole('RIDER')")
public class RiderOfferController {

    private final RiderOfferService offerService;

    public RiderOfferController(
            RiderOfferService offerService
    ) {
        this.offerService = offerService;
    }

    @GetMapping("/{id}/offers")
    public Map<String, List<RiderOfferService.OfferView>> offers(
            @PathVariable("id") UUID id,
            Authentication auth
    ) {
        verifyOwner(id, auth);

        return Map.of(
                "offers",
                offerService.getOffers(id)
        );
    }

    @PostMapping("/{id}/offers/{offerId}/accept")
    public OrderResponse accept(
            @PathVariable("id") UUID id,
            @PathVariable("offerId") UUID offerId,
            Authentication auth
    ) {
        verifyOwner(id, auth);

        return offerService.accept(id, offerId, auth);
    }

    private void verifyOwner(
            UUID riderId,
            Authentication auth
    ) {

        UUID actorId = UUID.fromString(auth.getName());

        if (!riderId.equals(actorId)) {

            throw new ApiException(
                    HttpStatus.FORBIDDEN,
                    "FORBIDDEN",
                    "Cannot access another rider's offers"
            );
        }
    }
}