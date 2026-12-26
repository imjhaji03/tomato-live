package com.tomato.live.actor;

import java.io.IOException;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Validator;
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
public class EvaluationController {
    private static final int MAX_BYTES = 4096;
    private static final ObjectReader INPUT = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .build().readerFor(EvaluationRequest.class);

    private final EvaluationActors actors;
    private final Validator validator;

    public EvaluationController(EvaluationActors actors, Validator validator) {
        this.actors = actors;
        this.validator = validator;
    }

    @Operation(summary = "Generate evaluation actors",
            description = "Anonymous only when evaluation mode is on. Up to 1,000 per role, 1–1,500 total, "
                    + "capacity 1–20, JSON up to 4 KiB. Returns bearer tokens for persisted actors.",
            requestBody = @RequestBody(required = true,
                    content = @Content(schema = @Schema(implementation = EvaluationRequest.class))))
    @PostMapping(value = "/api/eval/actors", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public EvaluationResponse generate(HttpServletRequest http) throws IOException {
        // Bound even chunked bodies before parsing. Keep strict coercion rules local to this contract.
        byte[] bytes = http.getInputStream().readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
        }
        EvaluationRequest request;
        try {
            request = INPUT.readValue(bytes);
        } catch (JacksonException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        if (request == null || !validator.validate(request).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        int total = request.riders() + request.restaurants() + request.customers();
        if (total < 1 || total > 1500) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        return actors.generate(request);
    }
}
