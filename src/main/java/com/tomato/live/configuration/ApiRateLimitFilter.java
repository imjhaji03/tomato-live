package com.tomato.live.configuration;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import com.tomato.live.auth.AuthenticatedActor;
import com.tomato.live.shared.ApiExceptionHandler;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import static org.springframework.http.HttpMethod.GET;
import static org.springframework.http.HttpMethod.POST;

final class ApiRateLimitFilter extends OncePerRequestFilter {
    private final ObjectMapper json;
    private final List<Rule> rules;
    private record Rule(List<RequestMatcher> routes, boolean client, TokenBuckets buckets, Counter rejected) {}

    ApiRateLimitFilter(Environment env, MeterRegistry meters, ObjectMapper json) {
        this.json = json;
        var matcher = PathPatternRequestMatcher.withDefaults();
        List<Rule> configured = new ArrayList<>();
        int maximumKeys = env.getRequiredProperty("tomato.rate-limit.max-keys-per-category", Integer.class);
        add(configured, env, meters, maximumKeys, "location", false, matcher.matcher(POST, "/api/riders/{id}/location"));
        add(configured, env, meters, maximumKeys, "offer-reads", false,
                matcher.matcher(GET, "/api/riders/{id}/offers"), matcher.matcher(GET, "/api/riders/{id}/route"));
        add(configured, env, meters, maximumKeys, "offer-accept", false,
                matcher.matcher(POST, "/api/riders/{id}/offers/{offerId}/accept"));
        add(configured, env, meters, maximumKeys, "orders", false, matcher.matcher(POST, "/api/orders"),
                matcher.matcher(GET, "/api/orders/{id}"), matcher.matcher(POST, "/api/orders/{id}/status"));
        add(configured, env, meters, maximumKeys, "support", false, matcher.matcher(POST, "/api/support/ask"));
        add(configured, env, meters, maximumKeys, "tracking", false, matcher.matcher(GET, "/api/orders/{id}/track"));
        add(configured, env, meters, maximumKeys, "payments", true, matcher.matcher(POST, "/api/payments/webhook"));
        add(configured, env, meters, maximumKeys, "evaluation", true, matcher.matcher(POST, "/api/eval/actors"));
        rules = List.copyOf(configured);
    }

    private static void add(List<Rule> rules, Environment env, MeterRegistry meters, int maximumKeys,
                            String category, boolean client, RequestMatcher... routes) {
        String[] quota = env.getRequiredProperty("tomato.rate-limit." + category).split(",", -1);
        if (quota.length != 2) {
            throw new IllegalArgumentException("Expected burst,tokens-per-minute for rate limit " + category);
        }
        var buckets = new TokenBuckets(Integer.parseInt(quota[0].strip()), Integer.parseInt(quota[1].strip()),
                maximumKeys, System::nanoTime);
        var counter = Counter.builder("tomato.api.rate_limit.rejections")
                .tag("category", category).register(meters);
        rules.add(new Rule(List.of(routes), client, buckets, counter));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (request.getDispatcherType() == DispatcherType.REQUEST) {
            for (Rule rule : rules) {
                if (rule.routes().stream().anyMatch(route -> route.matches(request))) {
                    if (reject(request, response, rule)) {
                        return;
                    }
                    break;
                }
            }
        }
        chain.doFilter(request, response);
    }

    private boolean reject(HttpServletRequest request, HttpServletResponse response, Rule rule) throws IOException {
        Object key;
        if (rule.client()) {
            key = request.getRemoteAddr();
        } else {
            var authentication = SecurityContextHolder.getContext().getAuthentication();
            if (authentication == null || !(authentication.getPrincipal() instanceof AuthenticatedActor actor)) {
                return false;
            }
            key = actor.id();
        }
        long retryAfter = rule.buckets().acquire(key);
        if (retryAfter == 0) {
            return false;
        }
        rule.rejected().increment();
        response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(retryAfter));
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        json.writeValue(response.getOutputStream(), ApiExceptionHandler.problem(HttpStatus.TOO_MANY_REQUESTS));
        return true;
    }
}
