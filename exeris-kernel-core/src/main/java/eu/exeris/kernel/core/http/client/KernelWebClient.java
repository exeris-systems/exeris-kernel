/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.http.client;

import eu.exeris.kernel.spi.http.HttpAttemptOutcome;
import eu.exeris.kernel.spi.http.HttpClientEngine;
import eu.exeris.kernel.spi.http.HttpClientRequestEnricher;
import eu.exeris.kernel.spi.http.HttpEncodedBody;
import eu.exeris.kernel.spi.http.HttpHeader;
import eu.exeris.kernel.spi.http.HttpMethod;
import eu.exeris.kernel.spi.http.HttpRequest;
import eu.exeris.kernel.spi.http.HttpRequestBodyEncoder;
import eu.exeris.kernel.spi.http.HttpRequestBodyEncoderRegistry;
import eu.exeris.kernel.spi.http.HttpRequestEncodingContext;
import eu.exeris.kernel.spi.http.HttpResponse;
import eu.exeris.kernel.spi.http.HttpResponseBodyDecoder;
import eu.exeris.kernel.spi.http.HttpResponseBodyDecoderRegistry;
import eu.exeris.kernel.spi.http.HttpResponseDecodingContext;
import eu.exeris.kernel.spi.http.HttpRetryPolicy;
import eu.exeris.kernel.spi.http.HttpVersion;
import eu.exeris.kernel.spi.http.RetryDecision;
import eu.exeris.kernel.spi.memory.LoanedBuffer;
import eu.exeris.kernel.spi.memory.MemoryAllocator;

import java.lang.foreign.MemorySegment;
import java.lang.reflect.Array;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Tier-neutral typed HTTP client façade over the {@link HttpClientEngine} SPI.
 *
 * <p>Composes:
 * <ul>
 *   <li>an {@link HttpClientEngine} driver (Community HTTP/1.1+2 today,
 *       Enterprise HTTP/3 in the future) — never directly referenced by
 *       generated client code,</li>
 *   <li>an {@link HttpRequestBodyEncoderRegistry} for outbound payloads
 *       (Jackson JSON by default in Community; alternative format drivers
 *       slot in behind the same SPI),</li>
 *   <li>an {@link HttpResponseBodyDecoderRegistry} for inbound payloads,</li>
 *   <li>an {@link HttpClientRequestEnricher} (ADR-032) for implicit context
 *       propagation (tenant identity, principal identity, future W3C
 *       {@code traceparent}).</li>
 * </ul>
 *
 * <h2>Threading model</h2>
 * <p>Every verb call blocks the calling virtual thread through
 * {@link HttpClientEngine#send(HttpRequest)}. No implicit async; concurrency is
 * the caller's responsibility via additional virtual threads.
 *
 * <h2>Memory ownership</h2>
 * <p>Request body: allocated by the resolved encoder via the supplied
 * {@link MemoryAllocator}; this client, as the caller of
 * {@link HttpClientEngine#send(HttpRequest)}, keeps ownership of it and releases
 * it after each attempt's {@code send} returns or throws, before any retry wait;
 * the engine reads it during {@code send} and neither closes nor retains it.
 * Response body: returned by the engine, decoded, closed in a
 * {@code finally}; callers never see the response buffer directly.
 *
 * <h2>Error mapping</h2>
 * <p>Non-2xx responses raise {@link WebClientException} carrying status code +
 * raw body. {@link WebClientException#isNotFound()} is the canonical 404
 * predicate consumed by generator-emitted entity clients.
 *
 * <p>Replaces the (removed) {@code CommunityWebClient} per ADR-034 —
 * {@code KernelClientGenerator}-emitted code references this tier-neutral
 * symbol so no {@code Community*} identity leaks into application source.
 *
 * @since 0.8
 */
// CyclomaticComplexity: execute()/buildRequest() codify the documented status-mapping +
// codec-resolution + buffer-release paths from ADR-034 §4; the branches are
// contract surface, not accidental complexity.
// CouplingBetweenObjects: facade composes the four SPI seams listed in ADR-034 §4
// (HttpClientEngine, request-body codec, response-body codec, request enricher) plus the
// shared HTTP carrier types — the coupling is the façade contract.
// PMD.GodClass / PMD.TooManyMethods: a cohesive client façade — typed verbs + codec adaptation + the
// ADR-045 retry loop all operate on the same handful of fields; the WMC / method growth is feature
// surface, not inflation (the retry helpers keep the loop readable rather than inlining duplicate
// null-checks / sleep logic).
// PMD.AvoidCatchingGenericException: this façade's error model maps unchecked transport/codec/policy
// RuntimeExceptions to WebClientException (or re-throws transport failures per ADR-026); the catch
// pattern is deliberate and class-wide, consolidated here to keep it in one place.
@SuppressWarnings({"PMD.CyclomaticComplexity", "PMD.CouplingBetweenObjects",
        "PMD.GodClass", "PMD.TooManyMethods", "PMD.AvoidCatchingGenericException"})
public final class KernelWebClient {

    private static final HttpVersion DEFAULT_VERSION = HttpVersion.HTTP_1_1;
    private static final String CONTENT_LENGTH = "content-length";
    private static final String CONTENT_TYPE = "content-type";
    private static final String ACCEPT = "accept";
    private static final String APPLICATION_JSON = "application/json";

    private static final int HTTP_2XX_LOWER = 200;
    private static final int HTTP_2XX_UPPER = 300;
    private static final int HTTP_NOT_FOUND = 404;

    private static final List<HttpHeader> ACCEPT_JSON_HEADERS =
            List.of(new HttpHeader(ACCEPT, APPLICATION_JSON));

    private static final byte[] EMPTY_BYTES = new byte[0];
    private static final long EMPTY_SIZE = 0L;
    private static final long NO_DELAY_MILLIS = 0L;

    private final HttpClientEngine engine;
    private final MemoryAllocator allocator;
    private final HttpRequestBodyEncoderRegistry requestEncoders;
    private final HttpResponseBodyDecoderRegistry responseDecoders;
    private final HttpClientRequestEnricher enricher;
    private final HttpRetryPolicy retryPolicy;
    private final String authority;

    /**
     * Creates a client with explicit enricher composition (ADR-032) and retry
     * policy (ADR-045).
     *
     * @param engine           a started client engine; the peer comes from the request's
     *                         authority, or from the engine's configured default when it
     *                         names none (ADR-074)
     * @param allocator        the kernel memory allocator (used by the resolved encoder)
     * @param requestEncoders  registry of outbound body encoders
     * @param responseDecoders registry of inbound body decoders
     * @param enricher         outbound request enricher (use {@link HttpClientRequestEnricher#noop()} for none)
     * @param retryPolicy      client-side retry policy (use {@link HttpRetryPolicy#none()} for no retry)
     * @throws NullPointerException if {@code engine}, {@code allocator}, {@code requestEncoders},
     *                               {@code responseDecoders}, {@code enricher}, or
     *                               {@code retryPolicy} is {@code null}
     */
    public KernelWebClient(
            HttpClientEngine engine,
            MemoryAllocator allocator,
            HttpRequestBodyEncoderRegistry requestEncoders,
            HttpResponseBodyDecoderRegistry responseDecoders,
            HttpClientRequestEnricher enricher,
            HttpRetryPolicy retryPolicy) {
        this(engine, allocator, requestEncoders, responseDecoders, enricher, retryPolicy, null);
    }

    private KernelWebClient(
            HttpClientEngine engine,
            MemoryAllocator allocator,
            HttpRequestBodyEncoderRegistry requestEncoders,
            HttpResponseBodyDecoderRegistry responseDecoders,
            HttpClientRequestEnricher enricher,
            HttpRetryPolicy retryPolicy,
            String authority) {
        this.engine = Objects.requireNonNull(engine, "engine must not be null");
        this.allocator = Objects.requireNonNull(allocator, "allocator must not be null");
        this.requestEncoders = Objects.requireNonNull(requestEncoders, "requestEncoders must not be null");
        this.responseDecoders = Objects.requireNonNull(responseDecoders, "responseDecoders must not be null");
        this.enricher = Objects.requireNonNull(enricher, "enricher must not be null");
        this.retryPolicy = Objects.requireNonNull(retryPolicy, "retryPolicy must not be null");
        this.authority = authority;
    }

    /**
     * Convenience constructor — explicit enricher, defaults the retry policy to
     * {@link HttpRetryPolicy#none()} (preserves the ADR-026 no-implicit-retry surface).
     *
     * @param engine           a started client engine; the peer comes from the request's
     *                         authority, or from the engine's configured default when it
     *                         names none (ADR-074)
     * @param allocator        the kernel memory allocator (used by the resolved encoder)
     * @param requestEncoders  registry of outbound body encoders
     * @param responseDecoders registry of inbound body decoders
     * @param enricher         outbound request enricher (use {@link HttpClientRequestEnricher#noop()} for none)
     * @throws NullPointerException if {@code engine}, {@code allocator}, {@code requestEncoders},
     *                               {@code responseDecoders}, or {@code enricher} is {@code null}
     */
    public KernelWebClient(
            HttpClientEngine engine,
            MemoryAllocator allocator,
            HttpRequestBodyEncoderRegistry requestEncoders,
            HttpResponseBodyDecoderRegistry responseDecoders,
            HttpClientRequestEnricher enricher) {
        this(engine, allocator, requestEncoders, responseDecoders, enricher, HttpRetryPolicy.none());
    }

    /**
     * Convenience constructor — defaults the enricher to
     * {@link HttpClientRequestEnricher#noop()} and the retry policy to
     * {@link HttpRetryPolicy#none()}.
     *
     * @param engine           a started client engine; the peer comes from the request's
     *                         authority, or from the engine's configured default when it
     *                         names none (ADR-074)
     * @param allocator        the kernel memory allocator
     * @param requestEncoders  registry of outbound body encoders
     * @param responseDecoders registry of inbound body decoders
     * @throws NullPointerException if {@code engine}, {@code allocator}, {@code requestEncoders},
     *                               or {@code responseDecoders} is {@code null}
     */
    public KernelWebClient(
            HttpClientEngine engine,
            MemoryAllocator allocator,
            HttpRequestBodyEncoderRegistry requestEncoders,
            HttpResponseBodyDecoderRegistry responseDecoders) {
        this(engine, allocator, requestEncoders, responseDecoders,
                HttpClientRequestEnricher.noop(), HttpRetryPolicy.none());
    }

    /**
     * Returns a client that addresses {@code authority}, sharing this one's engine, allocator,
     * codecs, enricher and retry policy.
     *
     * <p>A request names its own peer (ADR-074), so one engine serves many peers; this method reaches
     * that from the typed surface, whose verb methods otherwise send to the engine's configured
     * default. A view rather than four addressed overloads: the peer is
     * usually fixed for a run of calls, and {@code client.withAuthority(payments).get(...)} keeps
     * the verb methods to one shape each. The name mirrors {@link HttpRequest#withAuthority(String)}
     * deliberately — same meaning, same derived-copy shape, one vocabulary rather than two.
     *
     * <p>No validation here on purpose. The authority's shape is checked in exactly two places —
     * {@code HttpConfig} at construction for the configured default, and the engine at send for a
     * request — and a third copy of that rule inside a façade would be the fourth hand-synced
     * version of it. The engine's refusal already names the mistake.
     *
     * @param authority peer as {@code host:port} (IPv6 bracketed), or {@code null} to fall back to
     *                  the engine's configured default
     * @return a client bound to that peer, or {@code this} when it is already the bound one
     * @since 0.12
     */
    public KernelWebClient withAuthority(String authority) {
        if (Objects.equals(this.authority, authority)) {
            return this;
        }
        return new KernelWebClient(engine, allocator, requestEncoders, responseDecoders,
                enricher, retryPolicy, authority);
    }

    /**
     * Issues an HTTP {@code GET} against {@code path} and deserialises the
     * response body as {@code responseType}.
     *
     * @param <T>          response payload type
     * @param path         request-target path, relative to the addressed peer (see {@link #withAuthority(String)})
     * @param responseType target type, or {@code Void.class} to discard
     * @return the deserialised payload, or {@code null} when {@code responseType == Void.class}
     * @throws NullPointerException if {@code path} or {@code responseType} is {@code null}
     * @throws WebClientException   on any non-2xx response
     */
    public <T> T get(String path, Class<T> responseType) {
        return execute(HttpMethod.GET, path, null, responseType);
    }

    /**
     * Issues an HTTP {@code GET} against {@code path} and deserialises a JSON array
     * response as a {@code List<T>}.
     *
     * <p>{@link #get(String, Class)} cannot express this. Its only type handle is a
     * {@link Class}, and {@code List.class} is raw — it tells the decoder nothing about the
     * element type, so a JSON array comes back as a list of whatever the decoder's default
     * mapping produces (a {@code LinkedHashMap} per element, for the JSON driver) and the
     * first element access fails with a {@link ClassCastException} that names a type the
     * caller never wrote. An array class carries its component type, so
     * {@code T[].class} is a handle the existing decoder registry can honour: this method
     * decodes into an array and wraps it.
     *
     * <p>The returned list wraps the decoded array rather than copying it — nothing else
     * holds that array — and is unmodifiable. Element order is the wire order. A
     * {@code null} element is passed through rather than rejected: what the peer sent is
     * what the caller is told it sent.
     *
     * <p>Body framing is unchanged from {@link #get(String, Class)}: an empty response body
     * is an error, not an empty list. A peer with no items is expected to send {@code []}.
     *
     * @param <T>         element type
     * @param path        request-target path, relative to the addressed peer (see {@link #withAuthority(String)})
     * @param elementType the array's component type; must not be null
     * @return the decoded elements; never {@code null}, possibly empty
     * @throws NullPointerException if {@code path} or {@code elementType} is {@code null}
     * @throws WebClientException   on any non-2xx response, or when the body does not decode
     * @since 0.12
     */
    public <T> List<T> getList(String path, Class<T> elementType) {
        Objects.requireNonNull(elementType, "elementType must not be null");
        T[] decoded = execute(HttpMethod.GET, path, null, arrayTypeOf(elementType));
        return decoded == null ? List.of() : Collections.unmodifiableList(Arrays.asList(decoded));
    }

    // Diagnostics only. getName() renders an array as its JVM encoding ([Lcom.example.Widget;),
    // which is the shape getList() puts on this path; the canonical name reads as Widget[]. It is
    // null for an anonymous or local class, so the JVM name remains the fallback.
    private static String typeName(Class<?> type) {
        return Objects.requireNonNullElse(type.getCanonicalName(), type.getName());
    }

    // Array.newInstance is the only way to name T[] from a Class<T>; the cast is sound because
    // a zero-length array of T has exactly Class<T[]> as its class.
    @SuppressWarnings("unchecked")
    private static <T> Class<T[]> arrayTypeOf(Class<T> elementType) {
        return (Class<T[]>) Array.newInstance(elementType, 0).getClass();
    }

    /**
     * Issues an HTTP {@code POST} with a typed body and deserialises the
     * response body as {@code responseType}.
     *
     * @param <T>          response payload type
     * @param path         request-target path
     * @param body         request payload (encoded via the request encoder registry); must not be null
     * @param responseType target type, or {@code Void.class} to discard
     * @return the deserialised payload, or {@code null} when {@code responseType == Void.class}
     * @throws NullPointerException if {@code body}, {@code path}, or {@code responseType} is
     *                               {@code null}
     * @throws WebClientException   on any non-2xx response or codec failure
     */
    public <T> T post(String path, Object body, Class<T> responseType) {
        Objects.requireNonNull(body, "body must not be null for POST");
        return execute(HttpMethod.POST, path, body, responseType);
    }

    /**
     * Issues an HTTP {@code PUT} with a typed body and deserialises the
     * response body as {@code responseType}. Same contract as
     * {@link #post(String, Object, Class)} otherwise.
     *
     * <p>{@code PUT} is idempotent (RFC 9110 §9.2.2). A retry policy that retries idempotent requests,
     * as the Community default does, may therefore retry it on a transient failure with no
     * {@code Idempotency-Key} header, which {@code POST} and {@code PATCH} need for the same treatment.
     * The body is encoded again for each attempt.
     *
     * @param <T>          response payload type
     * @param path         request-target path
     * @param body         request payload (encoded via the request encoder registry); must not be null
     * @param responseType target type, or {@code Void.class} to discard
     * @return the deserialised payload, or {@code null} when {@code responseType == Void.class}
     * @throws NullPointerException if {@code body}, {@code path}, or {@code responseType} is
     *                               {@code null}
     * @throws WebClientException   on any non-2xx response or codec failure
     * @since 0.12
     */
    public <T> T put(String path, Object body, Class<T> responseType) {
        Objects.requireNonNull(body, "body must not be null for PUT");
        return execute(HttpMethod.PUT, path, body, responseType);
    }

    /**
     * Issues an HTTP {@code PATCH} with a typed body and deserialises the
     * response body as {@code responseType}. Same contract as
     * {@link #post(String, Object, Class)} otherwise.
     *
     * @param <T>          response payload type
     * @param path         request-target path
     * @param body         request payload (encoded via the request encoder registry); must not be null
     * @param responseType target type, or {@code Void.class} to discard
     * @return the deserialised payload, or {@code null} when {@code responseType == Void.class}
     * @throws NullPointerException if {@code body}, {@code path}, or {@code responseType} is
     *                               {@code null}
     * @throws WebClientException   on any non-2xx response or codec failure
     */
    public <T> T patch(String path, Object body, Class<T> responseType) {
        Objects.requireNonNull(body, "body must not be null for PATCH");
        return execute(HttpMethod.PATCH, path, body, responseType);
    }

    /**
     * Issues an HTTP {@code DELETE} against {@code path}. Most callers pass
     * {@code Void.class} as {@code responseType} to discard any response body.
     *
     * @param <T>          response payload type
     * @param path         request-target path
     * @param responseType target type, or {@code Void.class} to discard
     * @return the deserialised payload, or {@code null} when {@code responseType == Void.class}
     * @throws NullPointerException if {@code path} or {@code responseType} is {@code null}
     * @throws WebClientException   on any non-2xx response
     */
    public <T> T delete(String path, Class<T> responseType) {
        return execute(HttpMethod.DELETE, path, null, responseType);
    }

    // PMD.AvoidBranchingStatementAsLastInLoop: the retry loop terminates by returning the decoded
    // result on the first non-retried attempt — branching-as-last is the loop's exit, not a bug.
    // (RuntimeException catching is suppressed class-wide — see the type-level note.)
    @SuppressWarnings("PMD.AvoidBranchingStatementAsLastInLoop")
    private <T> T execute(HttpMethod method, String path, Object requestBody, Class<T> responseType) {
        Objects.requireNonNull(path, "path must not be null");
        Objects.requireNonNull(responseType, "responseType must not be null");

        int attempt = 0;
        while (true) {
            // ADR-045: the typed body is re-encoded each attempt; no LoanedBuffer is retained across
            // attempts, so the codec path's zero-leak invariant is untouched by retry.
            HttpRequest built = buildRequest(method, path, requestBody);
            HttpRequest request;
            HttpResponse response = null;
            RuntimeException transportFailure = null;
            // The engine reads the request body during send and neither closes nor retains it, so
            // this client releases it on every path out of the attempt, before the policy runs and
            // before any retry wait. The encoded buffer is the one closed, not request.body(): the
            // derived requests share that one buffer and take no reference of their own, so this is
            // exactly one close, and an enricher that substituted a body cannot make this client
            // release a buffer it never allocated. A bodyless request carries null, which
            // try-with-resources skips. The resource keeps its explicit type because this module's PMD
            // ruleset requires one (UseExplicitTypes); java:S7466 asks for the opposite.
            try (@SuppressWarnings("java:S7466") LoanedBuffer _ = built.body()) {
                request = addressAndEnrich(built);
                try {
                    response = engine.send(request);
                } catch (IllegalArgumentException refused) {
                    // The engine refuses the request itself and has sent nothing: the same request is
                    // refused again, so this is the caller's error and no attempt for the policy.
                    throw refused;
                } catch (RuntimeException ex) {
                    transportFailure = ex;
                }
            }

            if (transportFailure != null) {
                // No response/body yet — a policy throw here just propagates; nothing to release.
                RetryDecision decision = retryPolicy.decide(request,
                        HttpAttemptOutcome.ofFailure(transportFailure), attempt);
                if (!decision.retry()) {
                    throw transportFailure;
                }
                applyDelay(decision.delayMillis(), 0);
                attempt++;
                continue;
            }

            int status = response.status().code();
            boolean success = status >= HTTP_2XX_LOWER && status < HTTP_2XX_UPPER;
            if (!success && retryNonSuccess(request, response, status, attempt)) {
                attempt++;
                continue;
            }
            return finishAttempt(response, responseType, status);
        }
    }

    // ADR-074 decision 5: authority, THEN enrich, THEN send. The engine would substitute its default
    // inside send(), which is strictly after enrichment — so an enricher binding an outbound
    // credential's audience to the peer (ADR-040) would observe null every time. Resolving it here
    // makes the decision hold for every request this client sends, provided engine.defaultAuthority()
    // reports the default the engine dials: an engine that wraps or defers another answers it from
    // its own configuration rather than inheriting the interface's null.
    private HttpRequest addressAndEnrich(HttpRequest built) {
        HttpRequest addressed = built.withAuthority(authority);
        if (addressed.authority() == null) {
            addressed = addressed.withAuthority(engine.defaultAuthority());
        }
        return enricher.enrich(addressed);
    }

    /**
     * Handles a non-2xx response: consults the policy and, when it retries, closes this attempt's body
     * <em>before</em> the wait (no buffer held across the sleep) and applies the delay. Returns
     * {@code true} to retry (body already released) or {@code false} to finish (body still open for
     * {@link #finishAttempt}). A buggy policy's RuntimeException closes the body before propagating
     * (RuntimeException catching is suppressed class-wide — see the type-level note).
     */
    private boolean retryNonSuccess(HttpRequest request, HttpResponse response, int status, int attempt) {
        RetryDecision decision;
        try {
            decision = retryPolicy.decide(request, HttpAttemptOutcome.ofStatus(status, response.headers()), attempt);
        } catch (RuntimeException policyFailure) {
            closeBody(response.body());
            throw policyFailure;
        }
        if (!decision.retry()) {
            return false;
        }
        closeBody(response.body());   // close BEFORE the wait — no buffer held across the sleep
        applyDelay(decision.delayMillis(), status);
        return true;
    }

    private static void closeBody(LoanedBuffer body) {
        if (body != null) {
            body.close();
        }
    }

    /**
     * Waits {@code delayMillis} on the caller's virtual thread before the next attempt. On interrupt
     * the wait is abandoned with a {@link WebClientException} carrying {@code triggeringStatus} (0 for
     * a transport failure) so the retry-triggering status survives in diagnostics.
     */
    private static void applyDelay(long delayMillis, int triggeringStatus) {
        if (delayMillis <= NO_DELAY_MILLIS) {
            return;
        }
        try {
            Thread.sleep(delayMillis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new WebClientException(triggeringStatus, "", "Retry wait interrupted", ex);
        }
    }

    // Response body ownership transfers from engine.send() return, so the buffer lifecycle is
    // finalised in an explicit finally (via closeBody) rather than try-with-resources.
    private <T> T finishAttempt(HttpResponse response, Class<T> responseType, int status) {
        boolean success = status >= HTTP_2XX_LOWER && status < HTTP_2XX_UPPER;
        LoanedBuffer body = response.body();
        try {
            byte[] responseBytes = (body == null) ? EMPTY_BYTES : readAll(body);
            if (!success) {
                String responseBodyText = new String(responseBytes, StandardCharsets.UTF_8);
                throw new WebClientException(status, responseBodyText,
                        "HTTP " + status + " " + response.status().reasonPhrase(), null);
            }
            if (responseType == Void.class) {
                return null;
            }
            if (responseBytes.length == 0) {
                throw new WebClientException(status, "",
                        "Empty response body cannot deserialize to " + typeName(responseType), null);
            }
            return decodeSuccessBody(response, body, responseBytes, responseType, status);
        } finally {
            closeBody(body);
        }
    }

    // Decoder drivers wrap their binding exceptions in RuntimeException (typically IllegalStateException)
    // per ADR-034 §3; we re-wrap with status + raw body context for caller diagnostics. (RuntimeException
    // catching is suppressed class-wide — see the type-level note.)
    @SuppressWarnings("unchecked")
    private <T> T decodeSuccessBody(HttpResponse response,
                                    LoanedBuffer body,
                                    byte[] responseBytes,
                                    Class<T> responseType,
                                    int status) {
        String contentType = response.headers().stream()
                .filter(h -> h.nameEqualsIgnoreCase(CONTENT_TYPE))
                .map(HttpHeader::value)
                .findFirst()
                .orElse(null);
        HttpResponseBodyDecoder decoder = responseDecoders.resolve(responseType, contentType);
        if (decoder == null) {
            throw new WebClientException(status,
                    new String(responseBytes, StandardCharsets.UTF_8),
                    "No response body decoder for type " + typeName(responseType)
                            + " (content-type=" + contentType + ")", null);
        }
        // SPI decoder is intentionally generics-free; cast confined to this single site (ADR-034 §3).
        try {
            Object decoded = decoder.decode(body, responseType,
                    new HttpResponseDecodingContext(status, response.headers(), allocator));
            return (T) decoded;
        } catch (WebClientException wce) {
            throw wce;
        } catch (RuntimeException ex) {
            throw new WebClientException(status,
                    new String(responseBytes, StandardCharsets.UTF_8),
                    "Failed to deserialize response of type " + typeName(responseType), ex);
        }
    }

    // Outbound buffer must be released if anything throws between allocate() and the return of the
    // request, because execute() only takes over its release once it holds that request.
    // (RuntimeException catching is suppressed class-wide — see the type-level note.)
    private HttpRequest buildRequest(HttpMethod method, String path, Object body) {
        if (body == null) {
            return HttpRequest.noBody(method, path, DEFAULT_VERSION, ACCEPT_JSON_HEADERS);
        }
        HttpRequestBodyEncoder encoder = requestEncoders.resolve(body.getClass());
        if (encoder == null) {
            throw new WebClientException(0, "",
                    "No request body encoder for type " + body.getClass().getName(), null);
        }
        HttpRequestEncodingContext ctx = new HttpRequestEncodingContext(method, path, allocator);
        HttpEncodedBody encoded;
        try {
            encoded = encoder.encode(body, ctx);
        } catch (RuntimeException ex) {
            throw new WebClientException(0, "",
                    "Failed to serialize request body of type " + body.getClass().getName(), ex);
        }
        LoanedBuffer buf = encoded.body();
        try {
            long bodySize = buf == null ? EMPTY_SIZE : buf.size();
            List<HttpHeader> merged = new ArrayList<>(encoded.headers().size() + ACCEPT_JSON_HEADERS.size() + 1);
            merged.addAll(encoded.headers());
            merged.addAll(ACCEPT_JSON_HEADERS);
            merged.add(new HttpHeader(CONTENT_LENGTH, Long.toString(bodySize)));
            return new HttpRequest(method, path, DEFAULT_VERSION, List.copyOf(merged), buf);
        } catch (RuntimeException ex) {
            if (buf != null) {
                buf.close();   // no request carries it yet; release the loan locally.
            }
            throw ex;
        }
    }

    private static byte[] readAll(LoanedBuffer body) {
        long size = body.size();
        if (size == EMPTY_SIZE) {
            return EMPTY_BYTES;
        }
        byte[] out = new byte[Math.toIntExact(size)];
        MemorySegment.copy(body.segment(), 0L, MemorySegment.ofArray(out), 0L, size);
        return out;
    }

    /**
     * Thrown by {@link KernelWebClient} when the response status is non-2xx or
     * when body codec resolution / encoding / decoding fails. Carries the wire
     * status and the raw response body for caller diagnostics.
     *
     * <p>Generated client code (e.g., {@code KernelClientGenerator} output)
     * inspects {@link #isNotFound()} to map 404 responses to
     * {@link java.util.Optional#empty()} at the entity layer.
     */
    public static final class WebClientException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        /** Backing field for {@link #status()}. */
        private final int status;

        /** Backing field for {@link #responseBody()}. */
        private final String responseBody;

        /* default */ WebClientException(int status, String responseBody, String message, Throwable cause) {
            super(message, cause);
            this.status = status;
            this.responseBody = responseBody == null ? "" : responseBody;
        }

        /**
         * Wire status code at the time of the failure; {@code 0} if no response was received.
         *
         * @return the HTTP status code, or {@code 0} for a transport-level failure
         */
        public int status() {
            return status;
        }

        /**
         * Raw response body decoded as UTF-8, or empty string when unavailable.
         *
         * @return the raw response body, or an empty string when none was available
         */
        public String responseBody() {
            return responseBody;
        }

        /**
         * {@code true} when {@link #status()} equals 404 — the canonical "not found" predicate.
         *
         * @return {@code true} if this failure carries a 404 status
         */
        public boolean isNotFound() {
            return status == HTTP_NOT_FOUND;
        }
    }
}
