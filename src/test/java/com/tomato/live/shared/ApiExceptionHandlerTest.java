package com.tomato.live.shared;

import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;

class ApiExceptionHandlerTest {
    private final ApiExceptionHandler handler = new ApiExceptionHandler();

    @Test
    void sanitizesUnexpectedFailuresAndIncludesCorrelationId() {
        try (var ignored = MDC.putCloseable("correlationId", "test-1")) {
            var problem = handler.handle(new IllegalStateException("private details"));
            assertThat(problem.getStatus()).isEqualTo(500);
            assertThat(problem.getProperties()).containsEntry("correlationId", "test-1");
            assertThat(problem.toString()).doesNotContain("private details", "IllegalStateException");
        }
    }

    @Test
    void preservesHttpStatusWithoutEchoingExceptionDetails() {
        var problem = handler.handle(new ResponseStatusException(HttpStatus.BAD_REQUEST, "private details"));
        assertThat(problem.getStatus()).isEqualTo(400);
        assertThat(problem.toString()).doesNotContain("private details");
    }
}
