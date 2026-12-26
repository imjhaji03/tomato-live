package com.tomato.live.support;

import java.io.IOException;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;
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
class SupportController {
    private static final int MAX_BODY = 4096;
    private static final int MAX_QUESTION = 512;
    private static final ObjectReader INPUT = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .build().readerFor(Question.class);

    record Question(@JsonProperty("order_id") @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID orderId,
                    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, maxLength = MAX_QUESTION) String question) {}

    private final SupportService support;

    SupportController(SupportService support) {
        this.support = support;
    }

    @Operation(summary = "Ask about an owned order",
            description = "Customer only. Ask where the order is or why it is waiting. "
                    + "Responses use verified data and identify AI_TOOL_CALLS or FALLBACK.",
            requestBody = @RequestBody(required = true,
                    content = @Content(schema = @Schema(implementation = Question.class))))
    @ApiResponse(responseCode = "200", description = "Grounded support answer", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "Invalid request or question")
    @ApiResponse(responseCode = "401", description = "Authentication required")
    @ApiResponse(responseCode = "403", description = "Customer ownership required")
    @ApiResponse(responseCode = "413", description = "Payload exceeds 4 KiB")
    @PostMapping(value = "/api/support/ask", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    SupportService.Answer ask(@AuthenticationPrincipal AuthenticatedActor customer,
                              HttpServletRequest request) throws IOException {
        byte[] bytes = request.getInputStream().readNBytes(MAX_BODY + 1);
        if (bytes.length > MAX_BODY) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
        }
        Question question;
        try {
            question = INPUT.readValue(bytes);
        } catch (JacksonException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        if (question == null || question.orderId() == null || question.question() == null
                || question.question().isBlank() || question.question().length() > MAX_QUESTION
                || question.question().indexOf(0) >= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        return support.ask(customer, question.orderId(), question.question());
    }
}
