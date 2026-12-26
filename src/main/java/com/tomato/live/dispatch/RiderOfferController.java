package com.tomato.live.dispatch;

import java.util.UUID;

import com.tomato.live.auth.AuthenticatedActor;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/riders/{id}")
@SecurityRequirement(name = "actorJwt")
public class RiderOfferController {
    private final RiderOffers offers;

    RiderOfferController(RiderOffers offers) {
        this.offers = offers;
    }

    @Operation(summary = "Remaining stops for the authenticated rider",
            description = "Accepted assignments only. Recomputed from the latest position and pickup state. "
                    + "With batching off, shows the oldest active assignment.")
    @ApiResponse(responseCode = "200", description = "Ordered PICKUP and DELIVERY stops", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "403", description = "Rider ownership required")
    @GetMapping("/route")
    public RoutePlanner.Route route(@AuthenticationPrincipal AuthenticatedActor actor, @PathVariable UUID id) {
        return offers.route(actor, id);
    }

    @Operation(summary = "List the authenticated rider's pending, unexpired offers")
    @GetMapping("/offers")
    public RiderOffers.Pending pending(@AuthenticationPrincipal AuthenticatedActor actor, @PathVariable UUID id) {
        return offers.pending(actor, id);
    }

    @Operation(summary = "Accept a reserved offer before its deadline",
            description = "No body. Repeating an active acceptance returns the same offer and order. Pickup is separate.")
    @ApiResponse(responseCode = "200", description = "Assignment confirmed", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "401", description = "Missing or invalid rider authentication")
    @ApiResponse(responseCode = "403", description = "Rider ownership required")
    @ApiResponse(responseCode = "404", description = "Offer not found for this rider")
    @ApiResponse(responseCode = "409", description = "Expired, released or ineligible allocation")
    @PostMapping("/offers/{offerId}/accept")
    public RiderOffers.Offer accept(@AuthenticationPrincipal AuthenticatedActor actor,
                                    @PathVariable UUID id, @PathVariable UUID offerId) {
        return offers.accept(actor, id, offerId);
    }
}
