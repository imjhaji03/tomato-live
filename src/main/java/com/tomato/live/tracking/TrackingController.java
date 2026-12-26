package com.tomato.live.tracking;

import java.time.Instant;
import java.util.UUID;

import com.tomato.live.auth.AuthenticatedActor;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@SecurityRequirement(name = "actorJwt")
class TrackingController {
    private final TrackingStreams streams;

    TrackingController(TrackingStreams streams) {
        this.streams = streams;
    }

    @Operation(summary = "Stream order tracking snapshots for the owning customer",
            description = "Bearer authentication. Named snapshot events contain JSON. Updates may be coalesced. "
                    + "Reconnect for the current snapshot. Heartbeats are SSE comments.")
    @ApiResponse(responseCode = "200", description = "SSE snapshot events",
            content = @Content(mediaType = MediaType.TEXT_EVENT_STREAM_VALUE,
                    schema = @Schema(implementation = TrackingSnapshot.class)))
    @ApiResponse(responseCode = "401", description = "Authentication required")
    @ApiResponse(responseCode = "403", description = "Order ownership required")
    @ApiResponse(responseCode = "503", description = "Subscriber limit reached")
    @GetMapping(value = "/api/orders/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    ResponseEntity<SseEmitter> track(@AuthenticationPrincipal AuthenticatedActor actor,
                                     Authentication authentication, @PathVariable UUID id) {
        Instant expires = authentication.getDetails() instanceof Instant instant ? instant : null;
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM)
                .cacheControl(CacheControl.noStore().noTransform())
                .header("X-Accel-Buffering", "no")
                .body(streams.subscribe(actor, id, expires));
    }
}
