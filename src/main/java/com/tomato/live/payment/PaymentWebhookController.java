package com.tomato.live.payment;

import java.io.IOException;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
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
public class PaymentWebhookController {
    private static final int MAX_BYTES = 4096;
    private static final ObjectReader INPUT = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .build().readerFor(PaymentEvent.class);

    private final WebhookSignature signature;
    private final Payments payments;

    public PaymentWebhookController(WebhookSignature signature, Payments payments) {
        this.signature = signature;
        this.payments = payments;
    }

    public record Acknowledgement(String status) {}

    @Operation(summary = "Confirm a signed payment",
            description = "No JWT required. HMAC-SHA256 using the configured UTF-8 secret over "
                    + "the timestamp, a dot and the exact raw request bytes. Timestamp tolerance is 300 seconds. "
                    + "Identical authenticated retries return duplicate. Payload limit is 4 KiB.",
            parameters = @Parameter(name = "X-Signature", in = io.swagger.v3.oas.annotations.enums.ParameterIn.HEADER,
                    required = true, description = "t=<unix seconds>,v1=<64 hexadecimal characters>"),
            requestBody = @RequestBody(required = true,
                    content = @Content(schema = @Schema(implementation = PaymentEvent.class))),
            responses = {
                    @ApiResponse(responseCode = "200", description = "Applied or duplicate acknowledgement",
                            content = @Content(schema = @Schema(implementation = Acknowledgement.class))),
                    @ApiResponse(responseCode = "400", description = "Invalid payload or mismatched amount"),
                    @ApiResponse(responseCode = "401", description = "Missing, invalid or stale signature"),
                    @ApiResponse(responseCode = "404", description = "Unknown order"),
                    @ApiResponse(responseCode = "409", description = "Changed event payload or cancelled order"),
                    @ApiResponse(responseCode = "413", description = "Payload too large")})
    @PostMapping(value = "/api/payments/webhook", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public Acknowledgement receive(HttpServletRequest request) throws IOException {
        var headers = request.getHeaders("X-Signature");
        String header = headers.hasMoreElements() ? headers.nextElement() : null;
        if (header == null || headers.hasMoreElements()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }

        byte[] bytes = request.getInputStream().readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
        }
        byte[] hash = signature.verify(header, bytes);

        PaymentEvent event;
        try {
            event = INPUT.readValue(bytes);
        } catch (JacksonException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        if (event == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }

        // Reject acknowledged invalid business outcomes after the audit row has committed.
        return switch (payments.process(event, event.validatedOrderId(), hash)) {
            case APPLIED -> new Acknowledgement("applied");
            case DUPLICATE -> new Acknowledgement("duplicate");
            case AMOUNT_MISMATCH -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            case CANCELLED -> throw new ResponseStatusException(HttpStatus.CONFLICT);
        };
    }
}
