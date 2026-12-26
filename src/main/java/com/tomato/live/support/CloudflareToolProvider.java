package com.tomato.live.support;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
class CloudflareToolProvider {
    private static final String DEFAULT_MODEL = "@cf/meta/llama-3.3-70b-instruct-fp8-fast";
    private static final int MAX_RESPONSE_BYTES = 16384;
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final Pattern WORD = Pattern.compile("[a-z]+");
    private static final Set<String> QUESTION_WORDS = Set.of("where", "why", "what", "when", "is", "are",
            "my", "the", "order", "delivery", "rider", "restaurant", "late", "delay", "delayed",
            "waiting", "status", "eta", "arrive", "arriving", "time", "how", "long", "ready", "paid",
            "payment", "picked", "up", "cancelled", "delivered", "please", "tell", "me", "about", "now");

    private final URI endpoint;
    private final String token;
    private final String model;
    private final Duration timeout;
    private final Semaphore capacity;
    private final HttpClient http;

    @Autowired
    CloudflareToolProvider(@Value("${tomato.support.account-id}") String account,
                           @Value("${tomato.support.api-token}") String token,
                           @Value("${tomato.support.model}") String model,
                           @Value("${tomato.support.timeout-ms}") long timeoutMillis,
                           @Value("${tomato.support.max-concurrent}") int maxConcurrent) {
        this(account.matches("[a-fA-F0-9]{32}")
                ? URI.create("https://api.cloudflare.com/client/v4/accounts/" + account + "/ai/v1/chat/completions")
                : null, token, model, Duration.ofMillis(timeoutMillis), maxConcurrent);
    }

    CloudflareToolProvider(URI endpoint, String token, String model, Duration timeout, int maxConcurrent) {
        if (timeout.isNegative() || timeout.isZero() || timeout.toMillis() > 30000
                || maxConcurrent < 1 || maxConcurrent > 64) {
            throw new IllegalArgumentException("Invalid support provider limits");
        }
        this.endpoint = endpoint;
        this.token = token;
        this.model = model.isBlank() ? DEFAULT_MODEL : model;
        this.timeout = timeout;
        capacity = new Semaphore(maxConcurrent);
        http = endpoint == null || token.isBlank() ? null :
                HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    /** Empty result means deterministic fallback. No provider prose is returned. */
    List<SupportTool> select(String question) {
        if (http == null || !capacity.tryAcquire()) {
            return List.of();
        }
        CompletableFuture<HttpResponse<byte[]>> exchange = null;
        try {
            var definitions = Arrays.stream(SupportTool.values()).map(tool -> Map.of(
                    "type", "function", "function", Map.of("name", tool.name, "description", tool.description,
                            "parameters", Map.of("type", "object", "properties", Map.of(), "additionalProperties", false))))
                    .toList();
            var requestBody = Map.of("model", model, "max_tokens", 192, "temperature", 0,
                    "tool_choice", "auto", "tools", definitions, "messages", List.of(
                            Map.of("role", "system", "content", "Choose one or both support tools for the order question. "
                                    + "Call each at most once with empty arguments. The server supplies the order and renders the answer."),
                            Map.of("role", "user", "content", privateQuestion(question))));
            var request = HttpRequest.newBuilder(endpoint).timeout(timeout)
                    .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(requestBody))).build();
            exchange = http.sendAsync(request, info -> new LimitedBody());
            var response = exchange.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (response.statusCode() != 200) {
                return List.of();
            }
            return parse(JSON.readTree(response.body()));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return List.of();
        } catch (Exception unavailable) {
            // Provider failures and invalid tool requests have the same safe fallback.
            return List.of();
        } finally {
            if (exchange != null && !exchange.isDone()) {
                exchange.cancel(true);
            }
            capacity.release();
        }
    }

    @PreDestroy
    void close() {
        if (http != null) {
            http.shutdownNow();
        }
    }

    /** Send only a fixed vocabulary of support-question terms; omit all arbitrary customer text and identifiers. */
    private static String privateQuestion(String question) {
        var words = new LinkedHashSet<String>();
        var matcher = WORD.matcher(question.toLowerCase(Locale.ROOT));
        while (matcher.find()) {
            if (QUESTION_WORDS.contains(matcher.group())) {
                words.add(matcher.group());
            }
        }
        return words.isEmpty() ? "order status or delay" : String.join(" ", words);
    }

    private static List<SupportTool> parse(JsonNode response) {
        JsonNode choices = response.path("choices");
        if (!choices.isArray() || choices.size() != 1) {
            return List.of();
        }
        JsonNode calls = choices.get(0).path("message").path("tool_calls");
        if (!calls.isArray() || calls.isEmpty() || calls.size() > 2) {
            return List.of();
        }
        var selected = new ArrayList<SupportTool>();
        var ids = new HashSet<String>();
        for (JsonNode call : calls) {
            var id = call.path("id");
            var function = call.path("function");
            var name = function.path("name");
            var arguments = function.path("arguments");
            if (!"function".equals(call.path("type").asString("")) || !id.isString()
                    || id.asString().isBlank() || !ids.add(id.asString()) || !name.isString() || !arguments.isString()) {
                return List.of();
            }
            var parameters = JSON.readTree(arguments.asString());
            if (!parameters.isObject() || !parameters.isEmpty()) {
                return List.of();
            }
            SupportTool tool = SupportTool.fromName(name.asString());
            if (selected.contains(tool)) {
                return List.of();
            }
            selected.add(tool);
        }
        return List.copyOf(selected);
    }

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private Flow.Subscription subscription;

        @Override public CompletionStage<byte[]> getBody() { return result; }

        @Override public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1);
        }

        @Override public void onNext(List<ByteBuffer> buffers) {
            for (var buffer : buffers) {
                if (buffer.remaining() > MAX_RESPONSE_BYTES - bytes.size()) {
                    subscription.cancel();
                    result.completeExceptionally(new IllegalArgumentException("Provider response too large"));
                    return;
                }
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }
            subscription.request(1);
        }

        @Override public void onError(Throwable error) { result.completeExceptionally(error); }
        @Override public void onComplete() { result.complete(bytes.toByteArray()); }
    }
}
