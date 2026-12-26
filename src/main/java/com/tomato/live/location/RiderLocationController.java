package com.tomato.live.location;

import java.io.IOException;
import java.util.UUID;

import com.tomato.live.auth.AuthenticatedActor;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

@RestController
@SecurityRequirement(name = "actorJwt")
public class RiderLocationController {
    private static final int MAX_BYTES = 4096;
    private static final ObjectReader INPUT = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .build().readerFor(LocationPing.class);

    private final RiderLocations locations;

    public RiderLocationController(RiderLocations locations) {
        this.locations = locations;
    }

    @Operation(summary = "Update the authenticated rider's latest location",
            description = "WGS84 degrees. Optional ISO-8601 timestamp is used for ordering. Untimestamped pings "
                    + "update by server receipt. Older or equal device timestamps return ignored without refreshing freshness.",
            requestBody = @RequestBody(required = true,
                    content = @Content(schema = @Schema(implementation = LocationPing.class))),
            responses = {
                    @ApiResponse(responseCode = "200", description = "Accepted or ignored with current server receipt time",
                            content = @Content(schema = @Schema(implementation = RiderLocations.Update.class))),
                    @ApiResponse(responseCode = "400", description = "Invalid payload"),
                    @ApiResponse(responseCode = "401", description = "Missing or invalid actor authentication"),
                    @ApiResponse(responseCode = "403", description = "Rider ownership or profile required"),
                    @ApiResponse(responseCode = "413", description = "Payload exceeds 4 KiB")})
    @PostMapping(value = "/api/riders/{id}/location", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public RiderLocations.Update update(@AuthenticationPrincipal AuthenticatedActor actor,
                                        @PathVariable UUID id, HttpServletRequest request) throws IOException {
        byte[] bytes = request.getInputStream().readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
        }
        LocationPing ping;
        try {
            ping = INPUT.readValue(bytes);
        } catch (JacksonException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        if (ping == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        return locations.ingest(actor, id, ping);
    }
}
