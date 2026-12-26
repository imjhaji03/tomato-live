package com.tomato.live.configuration;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;
import java.util.function.BiPredicate;

import com.tomato.live.auth.ActorAuthentication;
import com.tomato.live.auth.ActorTokens;
import com.tomato.live.auth.AuthenticatedActor;
import com.tomato.live.order.OrderAccess;
import com.tomato.live.shared.ApiExceptionHandler;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import tools.jackson.databind.ObjectMapper;

import static com.tomato.live.auth.AuthenticatedActor.Role.*;
import static org.springframework.http.HttpMethod.GET;
import static org.springframework.http.HttpMethod.POST;

@Configuration(proxyBeanMethods = false)
class SecurityConfiguration {
    private final ObjectMapper json;

    SecurityConfiguration(ObjectMapper json) {
        this.json = json;
    }

    @Bean
    @Order(1)
    SecurityFilterChain api(HttpSecurity http, ActorTokens tokens, ActorAuthentication identities,
                            OrderAccess orders, @Value("${tomato.evaluation-enabled}") String evaluation,
                            Environment env, MeterRegistry meters) {
        var rider = owner((actor, id) -> actor.role() == RIDER && actor.owns(id));
        if (env.getRequiredProperty("tomato.rate-limit.enabled", Boolean.class)) {
            http.addFilterAfter(new ApiRateLimitFilter(env, meters, json), AuthorizationFilter.class);
        }
        return stateless(http.securityMatcher("/api/**"))
                .oauth2ResourceServer(oauth -> oauth
                        .jwt(jwt -> jwt.decoder(tokens.decoder()).jwtAuthenticationConverter(identities::authenticate))
                        .authenticationEntryPoint((req, res, ex) -> problem(res, HttpStatus.UNAUTHORIZED))
                        .accessDeniedHandler((req, res, ex) -> problem(res, HttpStatus.FORBIDDEN)))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(POST, "/api/payments/webhook").permitAll()
                        .requestMatchers(POST, "/api/eval/actors")
                            .access((user, context) -> new AuthorizationDecision("true".equalsIgnoreCase(evaluation)))
                        .requestMatchers(POST, "/api/orders", "/api/support/ask").hasRole("CUSTOMER")
                        .requestMatchers(GET, "/api/orders/{id}/track")
                            .access(owner((actor, id) -> actor.role() == CUSTOMER && orders.participant(actor, id)))
                        .requestMatchers(GET, "/api/orders/{id}")
                            .access(owner((actor, id) -> actor.role() == ADMIN || orders.participant(actor, id)))
                        .requestMatchers(POST, "/api/orders/{id}/status")
                            .access(owner((actor, id) -> actor.role() == ADMIN || orders.participant(actor, id)))
                        .requestMatchers(GET, "/api/riders/{id}/offers", "/api/riders/{id}/route").access(rider)
                        .requestMatchers(POST, "/api/riders/{id}/location", "/api/riders/{id}/offers/{offerId}/accept")
                            .access(rider)
                        .anyRequest().denyAll())
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((req, res, ex) -> problem(res, HttpStatus.UNAUTHORIZED))
                        .accessDeniedHandler((req, res, ex) -> problem(res, HttpStatus.FORBIDDEN)))
                .build();
    }

    @Bean
    SecurityFilterChain infrastructure(HttpSecurity http, @Value("${METRICS_TOKEN:}") String metricsToken) {
        byte[] expected = ("Bearer " + metricsToken).getBytes(StandardCharsets.UTF_8);
        return stateless(http)
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(GET, "/actuator/health", "/docs", "/swagger-ui/**",
                                "/v3/api-docs", "/v3/api-docs/swagger-config").permitAll()
                        .requestMatchers(GET, "/actuator/prometheus").access((user, context) -> {
                            String header = context.getRequest().getHeader(HttpHeaders.AUTHORIZATION);
                            return new AuthorizationDecision(!metricsToken.isBlank() && header != null
                                    && MessageDigest.isEqual(expected, header.getBytes(StandardCharsets.UTF_8)));
                        })
                        .anyRequest().denyAll())
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((req, res, ex) -> problem(res, HttpStatus.FORBIDDEN)))
                .build();
    }

    private static HttpSecurity stateless(HttpSecurity http) {
        // Credentials are never supplied by ambient cookies or sessions.
        return http.sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable);
    }

    private static AuthorizationManager<RequestAuthorizationContext> owner(
            BiPredicate<AuthenticatedActor, UUID> allowed) {
        return (user, context) -> {
            if (!(user.get().getPrincipal() instanceof AuthenticatedActor actor)) {
                return new AuthorizationDecision(false);
            }
            String id = context.getVariables().get("id");
            try {
                UUID uuid = UUID.fromString(id);
                return new AuthorizationDecision(uuid.toString().equalsIgnoreCase(id) && allowed.test(actor, uuid));
            } catch (IllegalArgumentException ex) {
                return new AuthorizationDecision(false);
            }
        };
    }

    private void problem(HttpServletResponse response, HttpStatus status) throws IOException {
        if (status == HttpStatus.UNAUTHORIZED) {
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        }
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        json.writeValue(response.getOutputStream(), ApiExceptionHandler.problem(status));
    }
}
