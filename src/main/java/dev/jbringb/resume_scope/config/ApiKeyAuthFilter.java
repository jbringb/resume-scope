package dev.jbringb.resume_scope.config;

import dev.jbringb.resume_scope.repository.ApiKeyRepository;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;
import reactor.core.publisher.Mono;

/**
 * Guards the data/AI endpoints ({@code /api/**}) against API keys resolved from the {@code api_key}
 * table (see {@code ApiKeySeeder} for how the legacy shared-secret env var seeds the first row).
 * Keys are looked up by a SHA-256 hash, never stored or compared in plaintext. Auth is enabled iff
 * {@code security.api-key} (env {@code API_KEY}) is set — this is determined at startup from config,
 * not from DB state, so there is no fail-open window during the startup race before seeding completes.
 * Non-{@code /api/} paths (e.g. {@code /health}, {@code /openapi.json}) are always allowed.
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1) // after SecurityHeadersFilter, so the 401s carry its headers
@RequiredArgsConstructor
public class ApiKeyAuthFilter implements WebFilter {

    // The resolved caller's api_key.id, stashed for downstream handlers (e.g. per-key usage/budget).
    public static final String API_KEY_ID_ATTRIBUTE = "apiKeyId";

    private static final String HEADER = "X-API-Key";

    // Matched the way the router matches controllers (decoded segments, ";" parameters ignored). A prefix
    // check on the raw path would let /%61pi/... or /api;x=1/... reach a controller without a key.
    private static final PathPattern PROTECTED_PATHS = PathPatternParser.defaultInstance.parse("/api/**");

    private final ApiKeyRepository apiKeyRepo;

    // Auth is enabled iff the legacy shared-secret config is set. Evaluated from config at startup
    // so the filter's "is auth on?" decision is never inferred from transient DB state.
    @Value("${security.api-key:}")
    private String legacyApiKey;

    // Reads the api_key.id this filter resolved for the request, or null when auth is disabled.
    public static UUID resolvedApiKeyId(ServerWebExchange exchange) {
        return exchange.getAttribute(API_KEY_ID_ATTRIBUTE);
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        if (!PROTECTED_PATHS.matches(exchange.getRequest().getPath().pathWithinApplication())) {
            return chain.filter(exchange);
        }
        if (!StringUtils.hasText(legacyApiKey)) {
            return chain.filter(exchange);
        }
        var provided = exchange.getRequest().getHeaders().getFirst(HEADER);
        if (!StringUtils.hasText(provided)) {
            return unauthorized(exchange);
        }
        return apiKeyRepo
                .findActiveByHash(ApiKeyHashing.sha256Hex(provided))
                // Resolve "no such key" before running the chain: the chain is a Mono<Void> and always completes
                // empty, so a switchIfEmpty after it would also send a 401 on top of every successful response.
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty())
                .flatMap(key -> {
                    if (key.isEmpty()) {
                        return unauthorized(exchange);
                    }
                    exchange.getAttributes().put(API_KEY_ID_ATTRIBUTE, key.get().getId());
                    return chain.filter(exchange);
                });
    }

    // Runs before the dispatcher, so the @RestControllerAdvice can't reach it — emit an RFC 7807
    // problem+json body here directly so every error path stays consistent.
    private Mono<Void> unauthorized(ServerWebExchange exchange) {
        var response = exchange.getResponse();
        response.setStatusCode(HttpStatus.UNAUTHORIZED);
        response.getHeaders().setContentType(MediaType.APPLICATION_PROBLEM_JSON);
        byte[] body = ("{\"type\":\"https://resume-scope.dev/errors/unauthorized\",\"title\":\"Unauthorized\","
                        + "\"status\":401,\"detail\":\"Missing or invalid API key.\"}")
                .getBytes(StandardCharsets.UTF_8);
        return response.writeWith(Mono.just(response.bufferFactory().wrap(body)));
    }
}
