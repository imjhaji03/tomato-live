package com.tomato.live.configuration;

import io.swagger.v3.oas.models.headers.Header;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class ApiDocumentation {
    @Bean
    OpenApiCustomizer apiErrors() {
        return api -> {
            api.getComponents().addSchemas("ApiProblem", new ObjectSchema()
                    .addProperty("status", new IntegerSchema()).addProperty("title", new StringSchema())
                    .addProperty("type", new StringSchema()).addProperty("instance", new StringSchema())
                    .addProperty("correlationId", new StringSchema()));
            api.getPaths().forEach((path, item) -> item.readOperations().forEach(operation -> {
                var responses = operation.getResponses();
                if (operation.getSecurity() != null && !operation.getSecurity().isEmpty()) {
                    responses.putIfAbsent("401", new ApiResponse().description("Missing or invalid bearer token"));
                    responses.putIfAbsent("403", new ApiResponse().description("Role or ownership check failed"));
                }
                if (operation.getRequestBody() != null) {
                    responses.putIfAbsent("400", new ApiResponse().description("Invalid request"));
                    responses.putIfAbsent("413", new ApiResponse().description("Body exceeds 4 KiB"));
                    responses.putIfAbsent("415", new ApiResponse().description("Expected application/json"));
                }
                if (path.equals("/api/eval/actors")) {
                    responses.addApiResponse("401", new ApiResponse().description("Evaluation disabled or invalid bearer"));
                    responses.addApiResponse("403", new ApiResponse().description("Evaluation disabled for authenticated caller"));
                }
                if (path.equals("/api/orders") || path.endsWith("/status")) {
                    responses.addApiResponse("409", new ApiResponse().description(path.endsWith("/status")
                            ? "Illegal transition or payment pending" : "Idempotency key reused with changed data"));
                }
                if (path.equals("/api/orders/{id}") || path.endsWith("/status")) {
                    responses.addApiResponse("404", new ApiResponse().description("Order unknown to administrator"));
                }
                if (path.endsWith("/accept")) {
                    responses.addApiResponse("400", new ApiResponse().description("Invalid offer UUID"));
                }
                responses.addApiResponse("429", new ApiResponse().description("Rate limit reached when enabled")
                        .addHeaderObject("Retry-After", new Header().description("Seconds before retry")
                                .schema(new IntegerSchema().minimum(java.math.BigDecimal.ONE))));
                // Springdoc otherwise infers the success payload even for rejected SSE subscriptions.
                responses.forEach((code, response) -> {
                    if (code.startsWith("4") || code.startsWith("5")) {
                        response.setContent(new Content().addMediaType("application/problem+json",
                                new MediaType().schema(new Schema<>().$ref("#/components/schemas/ApiProblem"))));
                    }
                });
            }));
        };
    }
}
