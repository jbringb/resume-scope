package dev.jbringb.resume_scope.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.jbringb.resume_scope.db.generated.tables.records.ApiKeyRecord;
import dev.jbringb.resume_scope.repository.ApiKeyRepository;
import java.net.URI;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

class ApiKeyAuthFilterTest {

    private final ApiKeyRepository apiKeyRepo = mock(ApiKeyRepository.class);

    private ApiKeyAuthFilter filterWithKey(String configuredKey) {
        var f = new ApiKeyAuthFilter(apiKeyRepo);
        ReflectionTestUtils.setField(f, "legacyApiKey", configuredKey);
        return f;
    }

    private static WebFilterChain recording(AtomicBoolean passedThrough) {
        return exchange -> {
            passedThrough.set(true);
            return Mono.empty();
        };
    }

    @Test
    void inertWhenNoKeyConfigured() {
        var filter = filterWithKey("");
        var passed = new AtomicBoolean(false);
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/job-roles"));

        filter.filter(exchange, recording(passed)).block();

        assertThat(passed).isTrue();
    }

    @Test
    void rejectsMissingHeaderWhenKeyIsConfigured() {
        var filter = filterWithKey("any-configured-key");
        var passed = new AtomicBoolean(false);
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/job-roles"));

        filter.filter(exchange, recording(passed)).block();

        assertThat(passed).isFalse();
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(exchange.getResponse().getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
    }

    @Test
    void rejectsWrongKey() {
        var filter = filterWithKey("any-configured-key");
        when(apiKeyRepo.findActiveByHash(anyString())).thenReturn(Mono.empty());
        var passed = new AtomicBoolean(false);
        var exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/job-roles").header("X-API-Key", "nope"));

        filter.filter(exchange, recording(passed)).block();

        assertThat(passed).isFalse();
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void allowsCorrectKeyAndStashesResolvedApiKeyId() {
        var filter = filterWithKey("any-configured-key");
        var keyId = UUID.randomUUID();
        var record = new ApiKeyRecord();
        record.setId(keyId);
        when(apiKeyRepo.findActiveByHash(anyString())).thenReturn(Mono.just(record));
        var passed = new AtomicBoolean(false);
        var exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/job-roles").header("X-API-Key", "secret"));

        filter.filter(exchange, recording(passed)).block();

        assertThat(passed).isTrue();
        assertThat(ApiKeyAuthFilter.resolvedApiKeyId(exchange)).isEqualTo(keyId);
    }

    @Test
    void leavesACompletedResponseAloneForACorrectKey() {
        var filter = filterWithKey("any-configured-key");
        var record = new ApiKeyRecord();
        record.setId(UUID.randomUUID());
        when(apiKeyRepo.findActiveByHash(anyString())).thenReturn(Mono.just(record));
        var exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/job-roles").header("X-API-Key", "secret"));

        // Commits the response like a real handler does; touching its headers afterwards throws.
        filter.filter(exchange, ex -> {
                    ex.getResponse().setStatusCode(HttpStatus.OK);
                    return ex.getResponse().setComplete();
                })
                .block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    // The router decodes each path segment and ignores ";" parameters, so these reach the same controllers.
    @ParameterizedTest
    @ValueSource(strings = {"/%61pi/job-roles", "/%61%70%69/job-roles", "/api;x=1/job-roles", "/%61pi;x=.y/job-roles"})
    void rejectsMissingHeaderForEncodedSpellingsOfTheApiPath(String path) {
        var filter = filterWithKey("any-configured-key");
        var passed = new AtomicBoolean(false);
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.method(HttpMethod.POST, URI.create(path)));

        filter.filter(exchange, recording(passed)).block();

        assertThat(passed).isFalse();
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void leavesNonApiPathsOpen() {
        var filter = filterWithKey("any-configured-key");
        var passed = new AtomicBoolean(false);
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/health"));

        filter.filter(exchange, recording(passed)).block();

        assertThat(passed).isTrue();
    }
}
