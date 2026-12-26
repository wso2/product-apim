/*
 *  Copyright (c) 2025, WSO2 LLC. (http://www.wso2.org) All Rights Reserved.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 */

package org.wso2.am.integration.cucumbertests.utils;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.toml.TomlMapper;
import com.jayway.jsonpath.JsonPath;
import org.apache.axiom.om.OMElement;
import org.apache.axiom.om.OMXMLBuilderFactory;
import org.apache.axiom.om.OMXMLParserWrapper;
import org.apache.axiom.om.xpath.AXIOMXPath;
import org.apache.commons.io.IOUtils;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.jaxen.JaxenException;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.apache.commons.lang3.StringUtils;
import org.wso2.am.integration.cucumbertests.utils.clients.SimpleHTTPClient;
import org.json.JSONTokener;
import org.skyscreamer.jsonassert.JSONAssert;
import org.skyscreamer.jsonassert.JSONCompareMode;
import org.testng.Assert;
import org.wso2.am.integration.test.utils.Constants;
import org.wso2.am.testcontainers.DynamicApimContainer;
import org.wso2.am.testcontainers.J2TemplateOverlay;
import org.wso2.am.testcontainers.NodeAppServer;
import org.wso2.carbon.automation.engine.context.beans.Tenant;
import org.wso2.carbon.automation.engine.context.beans.User;
import org.wso2.carbon.automation.test.utils.http.client.HttpResponse;

import java.io.*;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

public class Utils {
    
    private static final Log log = LogFactory.getLog(Utils.class);
    private static final ThreadLocal<Boolean> IN_RETRY_ATTEMPT = ThreadLocal.withInitial(() -> false);
    private static final ObjectMapper mapper = new ObjectMapper();
    private static final Pattern UNIQUE_PLACEHOLDER = Pattern.compile("\\$\\{UNIQUE:([^}]+)\\}");

    /** The block's APIM management base URL from the shared context; throws if the block has not booted yet. */
    public static String getBaseUrl() {
        return requiredContextUrl("baseUrl");
    }

    /** The block's gateway HTTPS base URL from the shared context; throws if the block has not booted yet. */
    public static String getBaseGatewayUrl() {
        return requiredContextUrl("baseGatewayUrl");
    }

    /** The block's gateway HTTP base URL, used only by parity scenarios whose legacy contract is HTTP-specific. */
    public static String getBaseGatewayHttpUrl() {
        return requiredContextUrl("baseGatewayHttpUrl");
    }

    /** The block's gateway {@code ws://} base URL from the shared context; throws if not booted yet. */
    public static String getBaseGatewayWsUrl() {
        return requiredContextUrl("baseGatewayWsUrl");
    }

    /** The block's gateway {@code wss://} base URL from the shared context; throws if not booted yet. */
    public static String getBaseGatewayWssUrl() {
        return requiredContextUrl("baseGatewayWssUrl");
    }

    /**
     * The block's WebSub EVENT-RECEIVER base URL (the synapse {@code WebhookServer} inbound,
     * {@code Constants.WEBSUB_EVENT_RECEIVER_PORT}) from the shared context; throws if not booted yet. This is
     * where an event SOURCE posts content for a WebSub API's hub to fan out — a DIFFERENT listener from the
     * gateway passthrough, so it is not derivable from {@link #getBaseGatewayUrl()}. Append the API's
     * {@code context}/version, {@code Constants.WEBSUB_EVENT_RECEIVER_RESOURCE} and {@code ?topic=<topic>}.
     */
    public static String getBaseWebSubEventReceiverUrl() {
        return requiredContextUrl("baseWebSubEventReceiverUrl");
    }

    /**
     * HOST-reachable base URL of the node backend app listening on {@code containerPort} — for reading a backend's
     * own state back from the test JVM (the sse-emitter's stream diagnostics, the websub-receiver's delivery log).
     * An API's ENDPOINT must instead point at {@code http://nodebackend:<containerPort>}, the in-network alias.
     *
     * <p>Only valid in a block that declares {@code initBackend=true} — {@code BlockLifecycleListener} has then
     * already started the singleton, so this resolves the running container's published port. In a block without
     * it this would boot the backend mid-scenario, which is why it is not a general-purpose helper.
     */
    public static String getNodeBackendUrl(int containerPort) {
        return NodeAppServer.getInstance().getBaseUrl(containerPort);
    }

    /**
     * Rewrites a host-published URL for a container that reaches the Docker host. Testcontainers may report
     * {@code localhost} (or a loopback address) for a published port; that address is valid from the test JVM but
     * points back to the calling container when used by a containerized product component.
     */
    public static String containerReachable(String url) {
        URI uri = URI.create(url);
        String host = uri.getHost();
        boolean loopback = host == null || host.isBlank() || "localhost".equalsIgnoreCase(host)
                || host.startsWith("127.");
        if (!loopback) {
            return url;
        }
        try {
            return new URI(uri.getScheme(), uri.getUserInfo(), "host.docker.internal", uri.getPort(),
                    uri.getPath(), uri.getQuery(), uri.getFragment()).toString();
        } catch (java.net.URISyntaxException e) {
            throw new IllegalArgumentException("Unable to make URL container-reachable: " + url, e);
        }
    }

    private static String requiredContextUrl(String key) {
        Object url = TestContext.get(key);
        if (url == null) {
            throw new IllegalStateException(key + " is not available in the test context yet");
        }
        return url.toString();
    }

    /** URL-encodes a value as UTF-8 — the one-liner formerly copied as {@code enc()}/{@code urlEncode()}. */
    public static String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /**
     * Tiered inter-poll pause for deadline-bounded retry loops: the loop's own base cadence for the first
     * minute (fast pass-detection, where nearly all polls succeed), then {@code max(base, 5s)} in the second
     * minute and {@code max(base, 10s)} beyond — easing off the server exactly when a long tail says it is
     * struggling (see {@code Constants.RUNTIME_PROPAGATION_TIMEOUT}: 180s window = one tier per minute). For a
     * loop whose whole window is under a minute this is identical to {@code Thread.sleep(base)}. Propagates
     * {@link InterruptedException} so cancellation stops at the loop's own interrupt handling. Pass the
     * instant the POLL began (typically the value the loop's deadline was computed from).
     */
    public static void pollPause(long pollStartMillis, long baseIntervalMillis) throws InterruptedException {
        long elapsed = System.currentTimeMillis() - pollStartMillis;
        long interval = elapsed < 60_000L ? baseIntervalMillis
                : elapsed < 120_000L ? Math.max(baseIntervalMillis, 5_000L)
                : Math.max(baseIntervalMillis, 10_000L);
        Thread.sleep(interval);
    }

    /**
     * One attempt inside {@link #pollWithin}: returns the attempt's outcome, or {@code null} when this attempt
     * did not satisfy the caller so polling should continue. Exception POLICY is deliberately the lambda's own
     * (each public contract below tolerates different failures); only {@link InterruptedException} is reserved,
     * and must always be propagated so cancellation is never mistaken for a failed attempt.
     */
    @FunctionalInterface
    private interface PollAttempt<T> {
        T attempt() throws InterruptedException;
    }

    /**
     * THE inter-poll mechanics every deadline-bounded wait in this module shares: paces with {@link #pollPause}
     * from {@code pollStart} and returns the first non-null attempt outcome, or {@code null} when the window
     * closes. Holds NO policy of its own — the accept condition, exception tolerance and failure verdict all
     * belong to the caller, which is exactly what lets the two very different public contracts built on it
     * ({@link #retryUntil} for a scenario's ASSERTION TARGET; {@code HealGate} for prerequisite state that
     * may need re-triggering)
     * share one implementation of the loop instead of forking it. Keep it that way: a policy flag here would
     * collapse the two contracts into one ambiguous method.
     */
    private static <T> T pollWithin(long pollStart, long deadline, PollAttempt<T> attempt)
            throws InterruptedException {
        return pollWithin(pollStart, deadline, attempt, Constants.RETRY_INTERVAL_TIME);
    }

    private static <T> T pollWithin(long pollStart, long deadline, PollAttempt<T> attempt, long pollIntervalMillis)
            throws InterruptedException {
        while (System.currentTimeMillis() < deadline) {
            T outcome = attempt.attempt();
            if (outcome != null) {
                return outcome;
            }
            pollPause(pollStart, pollIntervalMillis);
        }
        return null;
    }

    /** One attempt for {@link #retryUntil}: makes the call under test. Only {@link IOException} is retried. */
    @FunctionalInterface
    public interface RetryAttempt<T> {
        T attempt() throws IOException;
    }

    /** The accept condition for {@link #retryUntil}: true once an attempt's result is what the step awaited. */
    @FunctionalInterface
    public interface RetryAccept<T> {
        boolean isAcceptable(T result);
    }

    /**
     * THE retry envelope for a step whose RESULT IS THE ASSERTION TARGET (an invocation retried while a freshly
     * published API becomes routable): attempts until {@code accept} holds or the window closes, then returns
     * the LAST result so the caller can publish it as {@code httpResponse} and assert the EXACT expected value
     * itself (§7/§12). The deadline is {@code max(timeoutMillis, RUNTIME_PROPAGATION_TIMEOUT)} — the one ceiling,
     * so no call site can drift below it (one hand-rolled loop had, silently capping itself at 150s).
     *
     * <p>Contrast {@link HealGate#awaitOrHeal}, and pick deliberately — the choice states the intent:
     * <ul>
     *   <li>this returns the last result / that returns nothing (boolean probe);</li>
     *   <li>this retries ONLY {@link IOException} — a bad context key must fail FAST rather than be masked as a
     *       timeout (§7) / that treats every exception as not-ready, since during warm-up "not ready" and
     *       "probe threw" are indistinguishable;</li>
     *   <li>this is SIDE-EFFECT-FREE / that fires a MUTATING re-trigger to re-emit a dropped event;</li>
     *   <li>this leaves the verdict to the caller / that fails the test itself.</li>
     * </ul>
     * Using the readiness gate for an assertion target would both swallow fail-fast errors and rob the step of
     * its exact-value assertion; using this one for prerequisite state would never self-heal a dropped event.
     */
    public static <T> T retryUntil(long timeoutMillis, RetryAttempt<T> attempt, RetryAccept<T> accept)
            throws InterruptedException {
        return retryUntil(timeoutMillis, Constants.RETRY_INTERVAL_TIME, true, attempt, accept);
    }

    /**
     * Same retry contract as {@link #retryUntil(long, RetryAttempt, RetryAccept)}, with an explicit poll interval
     * and an exact timeout. This is for short, test-specific temporal preconditions; normal product readiness
     * polling must continue to use the shared propagation-timeout floor of the three-argument overload.
     */
    public static <T> T retryUntilWithInterval(long timeoutMillis, long pollIntervalMillis, RetryAttempt<T> attempt,
                                               RetryAccept<T> accept) throws InterruptedException {
        return retryUntil(timeoutMillis, pollIntervalMillis, false, attempt, accept);
    }

    /**
     * True while the current thread is running one {@link #retryUntil} attempt. Lets a request funnel bound a
     * stalled call so it fails as a retriable {@link IOException} instead of consuming the whole window.
     */
    public static boolean inRetryAttempt() {
        return IN_RETRY_ATTEMPT.get();
    }

    private static <T> T retryUntil(long timeoutMillis, long pollIntervalMillis, boolean applyPropagationFloor,
                                    RetryAttempt<T> attempt, RetryAccept<T> accept) throws InterruptedException {
        long pollStart = System.currentTimeMillis();
        long deadline = pollStart + (applyPropagationFloor
                ? Math.max(timeoutMillis, Constants.RUNTIME_PROPAGATION_TIMEOUT) : timeoutMillis);
        AtomicReference<T> lastResult = new AtomicReference<>();
        AtomicReference<String> lastTransportError = new AtomicReference<>();
        T accepted = pollWithin(pollStart, deadline, () -> {
            boolean enclosing = IN_RETRY_ATTEMPT.get();
            IN_RETRY_ATTEMPT.set(true);
            try {
                T result = attempt.attempt();
                lastResult.set(result);
                lastTransportError.set(null);
                return accept.isAcceptable(result) ? result : null;
            } catch (IOException transientDuringWarmup) {
                // Only transient connectivity is retried: a gateway still warming up refuses/severs the
                // connection. Anything else (e.g. IllegalArgumentException from TestContext.resolve on a
                // typo'd key) escapes to fail fast instead of being reported as a timeout.
                String description = describeCauseChain(transientDuringWarmup);
                if (!description.equals(lastTransportError.getAndSet(description))) {
                    log.info("Retried attempt threw after " + (System.currentTimeMillis() - pollStart)
                            + "ms of a " + (deadline - pollStart) + "ms window: " + description);
                }
                return null;
            } finally {
                IN_RETRY_ATTEMPT.set(enclosing);
            }
        }, pollIntervalMillis);
        return accepted != null ? accepted : lastResult.get();
    }

    private static String describeCauseChain(Throwable throwable) {
        StringBuilder description = new StringBuilder();
        for (Throwable cause = throwable; cause != null; cause = cause.getCause()) {
            if (description.length() > 0) {
                description.append(" <- ");
            }
            description.append(cause.getClass().getSimpleName()).append(": ").append(cause.getMessage());
        }
        return description.toString();
    }

    /** One sample for {@link #awaitSettledCount}: reads the counter under test. Only {@link IOException} is retried. */
    @FunctionalInterface
    public interface CountProbe {
        int sample() throws IOException;
    }

    /**
     * Outcome of {@link #awaitSettledCount}: the last value observed, whether it had STOPPED CHANGING, and how
     * many samples were taken (a diagnostic — one sample means the quiet window was never actually observed).
     * {@code value} is -1 when the probe never returned at all.
     */
    public record SettledCount(int value, boolean settled, int samples) { }

    /**
     * THE retry envelope for a step asserting a MONOTONIC COUNTER's final value: polls {@code probe} until the
     * value has been unchanged for {@code quietMillis}, and reports whether it settled so the caller can assert
     * both that it did and the EXACT value (§12).
     *
     * <p>Exists because {@link #retryUntil} CANNOT express this assertion safely. Its accept condition can only
     * say "has it reached N yet", so the natural spelling is accept on {@code count >= N} then assert
     * {@code == N} — which passes the instant the counter touches N, while more arrivals are still in flight. That
     * is the §12-forbidden widened form wearing an exact assertion: an OVER-delivery lands after the step already
     * passed, so a duplicate or an unthrottled extra is INVISIBLE. Waiting a fixed period instead would be a
     * {@code Thread.sleep} (§4) and would still only move the race. Settling is the only formulation that both
     * bounds the wait and can observe an over-count, and it is what makes "exactly N were delivered" a real
     * assertion rather than "at least N had been delivered at some sampling instant".
     *
     * <p>Sound ONLY for a counter that stops changing once the system is quiescent (deliveries for a fixed set of
     * published events). Never use it for a counter something keeps incrementing — that can never settle. Pick
     * {@code quietMillis} comfortably above the observed gap BETWEEN two arrivals, not above the total fan-out
     * time: a gap longer than the quiet window would settle early and under-count.
     *
     * <p>{@code timeoutMillis} is a FLOOR, not a bound: like {@link #retryUntil} this deadline is
     * {@code max(timeoutMillis, RUNTIME_PROPAGATION_TIMEOUT)}, so a call site CANNOT ask for a shorter wait than
     * the shared propagation ceiling. Passing a small value to cap the pathological case does nothing — a counter
     * that never goes quiet still polls for the full ceiling. What actually bounds the normal case is
     * {@code quietMillis}: the call returns as soon as the value holds still for that long, so a settled counter
     * costs one quiet window regardless of what is passed here.
     */
    public static SettledCount awaitSettledCount(long quietMillis, long timeoutMillis, CountProbe probe)
            throws InterruptedException {
        long pollStart = System.currentTimeMillis();
        long deadline = pollStart + Math.max(timeoutMillis, Constants.RUNTIME_PROPAGATION_TIMEOUT);
        AtomicReference<Integer> lastValue = new AtomicReference<>();
        AtomicReference<Long> lastChange = new AtomicReference<>(pollStart);
        AtomicReference<Integer> samples = new AtomicReference<>(0);
        SettledCount settled = pollWithin(pollStart, deadline, () -> {
            int value;
            try {
                value = probe.sample();
            } catch (IOException transientDuringWarmup) {
                // Same tolerance as retryUntil: only connectivity is retried, anything else fails fast.
                return null;
            }
            samples.set(samples.get() + 1);
            long now = System.currentTimeMillis();
            if (!Integer.valueOf(value).equals(lastValue.getAndSet(value))) {
                // Changed (this includes the very first sample) — restart the quiet window.
                lastChange.set(now);
                return null;
            }
            return now - lastChange.get() >= quietMillis ? new SettledCount(value, true, samples.get()) : null;
        });
        return settled != null ? settled
                : new SettledCount(lastValue.get() == null ? -1 : lastValue.get(), false, samples.get());
    }

    /**
     * Emits the terminal grep-able diagnostic ({@code "auth-reject:"}) when polling for a different status
     * ends on an unexpected authentication rejection. Individual unexpected 401 responses are logged by
     * {@link #logUnexpectedAuthRejectionAttempt} as they occur, including transient responses before recovery.
     *
     * <p>Logs the token's {@code jti} deliberately: the gateway's revoked-JWT map and invalid-token cache are
     * both keyed by it, so a jti can be correlated with a gateway cache hit. This method summarizes the final
     * response; it does not imply that every earlier retry had the same result.
     */
    public static String logAuthRejection(String what, String tokenContextKey, String token, int statusCode,
                                          String responseBody, long elapsedMillis) {
        StringBuilder detail = new StringBuilder("auth-reject: ").append(what)
                .append(" ended with status ").append(statusCode)
                .append(" after ").append(elapsedMillis / 1000).append("s of retries");
        if (tokenContextKey != null) {
            detail.append("; credential context key='").append(tokenContextKey).append('\'');
        }
        detail.append("; ").append(describeCredential(token));
        String body = responseBody == null ? "" : responseBody.trim();
        if (!body.isBlank()) {
            detail.append("; gateway said ").append(body.length() > 300 ? body.substring(0, 300) + "..." : body);
        }
        detail.append(". A credential rejected on EVERY attempt is a REVOKED/invalidated credential, not a "
                + "propagation delay — match the jti above against the gateway log ('revoked jwt token map' / "
                + "'invalid token cache' at DEBUG); replaying it cannot recover.");
        String message = detail.toString();
        log.warn(message);
        return message;
    }

    /** Logs an individual unexpected 401 observed while polling for a different expected invocation status. */
    public static void logUnexpectedAuthRejectionAttempt(String what, String tokenContextKey, String token,
                                                         String responseBody, int attemptNumber,
                                                         long elapsedMillis) {
        StringBuilder detail = new StringBuilder("auth-reject-attempt: ").append(what)
                .append(" returned unexpected status 401 on response attempt #").append(attemptNumber)
                .append(" after ").append(elapsedMillis).append("ms");
        if (tokenContextKey != null) {
            detail.append("; credential context key='").append(tokenContextKey).append('\'');
        }
        detail.append("; ").append(describeCredential(token));
        String body = responseBody == null ? "" : responseBody.trim();
        if (!body.isBlank()) {
            detail.append("; gateway said ").append(body.length() > 300 ? body.substring(0, 300) + "..." : body);
        }
        log.warn(detail.toString());
    }

    /**
     * Best-effort identification of a credential for {@link #logAuthRejection} — the JWT claims that pin WHICH
     * token was rejected ({@code jti}, issuing client and expiry) without validating anything. Never throws:
     * an opaque (non-JWT) token or an unparseable payload degrades to a masked form, because a diagnostic that
     * can fail is worse than no diagnostic.
     */
    private static String describeCredential(String token) {
        if (token == null || token.isBlank()) {
            return "credential=<absent>";
        }
        String masked = token.length() <= 12 ? "***"
                : token.substring(0, 6) + "..." + token.substring(token.length() - 4);
        try {
            JSONObject claims = new JSONObject(JwtTestUtils.decodePayload(token));
            StringBuilder described = new StringBuilder("jti=").append(claims.optString("jti", "<none>"));
            for (String claim : new String[] {"azp", "client_id", "sub", "exp"}) {
                if (claims.has(claim)) {
                    described.append(' ').append(claim).append('=').append(claims.opt(claim));
                }
            }
            return described.append(" token=").append(masked).toString();
        } catch (RuntimeException notAJwt) {
            return "credential=" + masked + " (opaque or unparseable — no jti to correlate)";
        }
    }

    /**
     * Extracts a query parameter's decoded value from a URL, or {@code null} when absent. Splits on
     * {@code &}/{@code =} rather than regex-matching the name, so a parameter whose name suffixes another's
     * (e.g. {@code code} vs {@code session_code}) is never mismatched.
     */
    public static String queryParam(String url, String name) {
        if (url == null) {
            return null;
        }
        int q = url.indexOf('?');
        if (q < 0) {
            return null;
        }
        for (String pair : url.substring(q + 1).split("&")) {
            int eq = pair.indexOf('=');
            String k = eq < 0 ? pair : pair.substring(0, eq);
            if (k.equals(name)) {
                String v = eq < 0 ? "" : pair.substring(eq + 1);
                return java.net.URLDecoder.decode(v, StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    /**
     * Copies a classpath resource into a delete-on-exit temp file (for multipart uploads that need a
     * {@link File}), failing clearly when the resource is missing.
     */
    public static File classpathToTempFile(String resourcePath, String tempPrefix, String tempSuffix)
            throws IOException {
        try (InputStream in = Utils.class.getClassLoader().getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new FileNotFoundException("Classpath resource not found: " + resourcePath);
            }
            // NIO's createTempFile creates the file with owner-only access ALREADY APPLIED (0600 on POSIX,
            // owner-restricted ACLs elsewhere), unlike File.createTempFile whose mode is umask-dependent and
            // typically world-readable (0644). The JDK owns that platform difference, so no manual
            // PosixFilePermissions-with-fallback branching is needed — and the permissions are in place before
            // any content is written, since the file is created restricted rather than tightened afterwards.
            File temp = Files.createTempFile(tempPrefix, tempSuffix).toFile();
            temp.deleteOnExit();
            Files.copy(in, temp.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return temp;
        }
    }

    /** Reads a classpath resource as a UTF-8 string, failing clearly when it is missing. */
    public static String readClasspathResource(String resourcePath) throws IOException {
        try (InputStream in = Utils.class.getClassLoader().getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new FileNotFoundException("Classpath resource not found: " + resourcePath);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    public static String getDCREndpointURL(String baseUrl) {

        return baseUrl + Constants.DEFAULT_DCR_EP;
    }

    public static String getAPIMTokenEndpointURL(String baseUrl) {

        return baseUrl + Constants.DEFAULT_APIM_TOKEN_EP;
    }

    public static String getRevokeEndpointURL(String baseUrl) {

        return baseUrl + Constants.DEFAULT_APIM_REVOKE_EP;
    }

    public static String getUserInfoEndpointURL(String baseUrl) {

        return baseUrl + Constants.DEFAULT_APIM_USERINFO_EP;
    }

    /** The carbon-health-check framework's REST endpoint: {@code GET /api/health-check/v1.0/health}. Unauthenticated. */
    public static String getHealthCheckEndpointURL(String baseUrl) {

        return baseUrl + Constants.DEFAULT_HEALTH_CHECK_EP;
    }

    /**
     * Tenant-aware OIDC userinfo endpoint. A super-tenant token uses {@code oauth2/userinfo}; a TENANT token must
     * be presented at the tenant-qualified {@code t/<tenant>/oauth2/userinfo} path — the actor's {@code @domain}
     * does NOT re-route the super path by itself, so calling the un-prefixed endpoint with a tenant token exercises
     * the super-tenant route instead (which is what the no-arg overload above does). Mirrors
     * {@link #getIntrospectEndpointURL(String, String)} and the legacy
     * {@code OpenIDTokenAPITestCase#testCallUserInfoApiWithOpenIdJWTAccessToken}, which prefixes
     * {@code t/<tenant>/} for any non-super tenant.
     */
    public static String getUserInfoEndpointURL(String baseUrl, String tenantDomain) {
        return Constants.SUPER_TENANT_DOMAIN.equals(tenantDomain)
                ? baseUrl + Constants.DEFAULT_APIM_USERINFO_EP
                : baseUrl + "t/" + tenantDomain + "/" + Constants.DEFAULT_APIM_USERINFO_EP;
    }

    /** OAuth2 token introspection endpoint: {@code oauth2/introspect} (POST {@code token=…} with Basic admin auth). */
    public static String getIntrospectEndpointURL(String baseUrl) {
        return baseUrl + "oauth2/introspect";
    }

    /**
     * Tenant-aware OAuth2 introspection endpoint. A super-tenant token uses {@code oauth2/introspect}; a tenant
     * token MUST be introspected at the tenant-qualified {@code t/<tenant>/oauth2/introspect} path (the super
     * path returns 401 "Authorization failure" for a tenant-admin caller/token).
     */
    public static String getIntrospectEndpointURL(String baseUrl, String tenantDomain) {
        return Constants.SUPER_TENANT_DOMAIN.equals(tenantDomain)
                ? baseUrl + "oauth2/introspect"
                : baseUrl + "t/" + tenantDomain + "/oauth2/introspect";
    }

    /** Carbon IdentityProviderMgtService SOAP endpoint (register/verify a trusted IdP for the JWT-bearer grant). */
    public static String getIdentityProviderMgtServiceURL(String baseUrl) {
        return baseUrl + "services/IdentityProviderMgtService";
    }

    /** Admin change-application-owner: {@code POST api/am/admin/v4/applications/{applicationId}/change-owner?owner=…}. */
    public static String getChangeApplicationOwnerURL(String baseUrl, String applicationId, String owner) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "applications/"
                + URLEncoder.encode(applicationId, StandardCharsets.UTF_8) + "/change-owner?owner="
                + URLEncoder.encode(owner, StandardCharsets.UTF_8);
    }

    public static String getAPICreateEndpointURL(String baseUrl, String resourceType) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + resourceType;
    }

    /** Service Catalog REST base: {@code api/am/service-catalog/v1/}. */
    private static final String SERVICE_CATALOG_BASE = "api/am/service-catalog/v1/";

    /** Service Catalog — services collection: {@code /services} (POST multipart create). */
    public static String getServiceCatalogURL(String baseUrl) {
        return baseUrl + SERVICE_CATALOG_BASE + "services";
    }

    /** Service Catalog — import a services archive: {@code /services/import} (POST multipart zip + overwrite). */
    public static String getServiceCatalogImportURL(String baseUrl, boolean overwrite) {
        return baseUrl + SERVICE_CATALOG_BASE + "services/import?overwrite=" + overwrite;
    }

    /**
     * Service Catalog — export a service as a zipped archive: {@code /services/export?name=&version=} (GET). The
     * service is addressed by name+version (NOT id), so a wrong name yields a 404 even when the version exists.
     */
    public static String getServiceCatalogExportURL(String baseUrl, String name, String version) {
        return baseUrl + SERVICE_CATALOG_BASE + "services/export?name=" + urlEncode(name)
                + "&version=" + urlEncode(version);
    }

    /** Service Catalog — a single service by id: {@code /services/{id}} (GET/PUT/DELETE). */
    public static String getServiceCatalogByIdURL(String baseUrl, String serviceId) {
        return baseUrl + SERVICE_CATALOG_BASE + "services/" + serviceId;
    }

    /** Service Catalog — a service's definition: {@code /services/{id}/definition} (GET). */
    public static String getServiceCatalogDefinitionURL(String baseUrl, String serviceId) {
        return baseUrl + SERVICE_CATALOG_BASE + "services/" + serviceId + "/definition";
    }

    /** Service Catalog — a service's usage (APIs using it): {@code /services/{id}/usage} (GET). */
    public static String getServiceCatalogUsageURL(String baseUrl, String serviceId) {
        return baseUrl + SERVICE_CATALOG_BASE + "services/" + serviceId + "/usage";
    }

    /** Service Catalog — search services: {@code /services?name=&version=&definitionType=&key=&sortBy=&sortOrder=&limit=&offset=}. */
    public static String getServiceCatalogSearchURL(String baseUrl, Map<String, String> params) {
        StringBuilder url = new StringBuilder(baseUrl + SERVICE_CATALOG_BASE + "services");
        List<String> qp = new ArrayList<>();
        for (Map.Entry<String, String> e : params.entrySet()) {
            if (e.getValue() != null && !e.getValue().isEmpty()) {
                qp.add(e.getKey() + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
            }
        }
        if (!qp.isEmpty()) {
            url.append("?").append(String.join("&", qp));
        }
        return url.toString();
    }

    /** Gateway internal REST API artifact endpoints ({@code api/am/gateway/v2/}, Basic admin auth). {@code kind}
     *  is one of {@code api-artifact} / {@code end-points} / {@code local-entry} / {@code sequence}. */
    public static String getGatewayArtifactURL(String baseUrl, String kind, String apiName, String version,
                                               String tenantDomain) {
        return baseUrl + Constants.GATEWAY + kind
                + "?apiName=" + URLEncoder.encode(apiName, StandardCharsets.UTF_8)
                + "&version=" + URLEncoder.encode(version, StandardCharsets.UTF_8)
                + "&tenantDomain=" + URLEncoder.encode(tenantDomain, StandardCharsets.UTF_8);
    }

    /** Gateway management URL, distinct from the data-plane invocation URL in a distributed runtime. */
    public static String getBaseGatewayManagementUrl() {
        return requiredContextUrl("baseGatewayManagementUrl");
    }

    /** Traffic Manager management URL, distinct from the Gateway management URL in distributed topology. */
    public static String getBaseTrafficManagerManagementUrl() {
        return requiredContextUrl("baseTrafficManagerManagementUrl");
    }

    /** Publisher — endpoint-certificate collection: {@code /endpoint-certificates} (POST multipart upload). */
    public static String getEndpointCertificatesURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "endpoint-certificates";
    }

    /** Publisher — endpoint-certificate search by endpoint and/or alias: {@code /endpoint-certificates?alias=&endpoint=}. */
    public static String getEndpointCertificatesSearchURL(String baseUrl, String endpoint, String alias) {
        StringBuilder url = new StringBuilder(baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "endpoint-certificates");
        java.util.List<String> params = new java.util.ArrayList<>();
        if (endpoint != null && !endpoint.isEmpty()) {
            params.add("endpoint=" + URLEncoder.encode(endpoint, StandardCharsets.UTF_8));
        }
        if (alias != null && !alias.isBlank()) {
            params.add("alias=" + URLEncoder.encode(alias, StandardCharsets.UTF_8));
        }
        if (!params.isEmpty()) {
            url.append("?").append(String.join("&", params));
        }
        return url.toString();
    }

    /** Publisher — a single endpoint-certificate by alias: {@code /endpoint-certificates/{alias}} (DELETE). */
    public static String getEndpointCertificateByAliasURL(String baseUrl, String alias) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "endpoint-certificates/"
                + URLEncoder.encode(alias, StandardCharsets.UTF_8);
    }

    /** Publisher — endpoint-certificate usage: {@code /endpoint-certificates/{alias}/usage?limit=&offset=} (GET). */
    public static String getEndpointCertificateUsageURL(String baseUrl, String alias, int limit, int offset) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "endpoint-certificates/"
                + URLEncoder.encode(alias, StandardCharsets.UTF_8) + "/usage?limit=" + limit + "&offset=" + offset;
    }

    public static String getResourceEndpointURL(String baseUrl, String resourceType, String resourceId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + resourceType + "/" + resourceId;
    }

    /**
     * Publisher SOAP-to-REST conversion resource-policy list: {@code /apis/{apiId}/resource-policies?sequenceType=}
     * (GET). {@code sequenceType} is the one required query param (in|out); returns the {@code {list:[...]}} of
     * generated in/out sequences. The generic resource GET ({@link #getResourceEndpointURL}) cannot express this
     * sub-path plus required query param, so it has its own builder.
     */
    public static String getApiResourcePoliciesURL(String baseUrl, String apiId, String sequenceType) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/" + apiId
                + "/resource-policies?sequenceType=" + urlEncode(sequenceType);
    }

    /** Single resource policy by id: {@code /apis/{apiId}/resource-policies/{resourcePolicyId}} (GET/PUT). */
    public static String getApiResourcePolicyByIdURL(String baseUrl, String apiId, String resourcePolicyId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/" + apiId
                + "/resource-policies/" + resourcePolicyId;
    }

    /** Publisher API endpoints sub-resource collection: {@code /apis/{apiId}/endpoints} (POST add, GET list). */
    public static String getApiEndpointsURL(String baseUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/" + apiId + "/endpoints";
    }

    /** Publisher security audit report: {@code /apis/{apiId}/auditapi} (GET). */
    public static String getSecurityAuditURL(String baseUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/" + apiId + "/auditapi";
    }

    /** Publisher endpoint-validation probe: {@code /apis/validate-endpoint?endpointUrl=&apiId=} (POST). */
    public static String getValidateEndpointURL(String baseUrl, String endpointUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/validate-endpoint?endpointUrl="
                + URLEncoder.encode(endpointUrl, StandardCharsets.UTF_8) + "&apiId="
                + URLEncoder.encode(apiId, StandardCharsets.UTF_8);
    }

    /** Publisher GraphQL per-field complexity config: {@code /apis/{apiId}/graphql-policies/complexity} (GET/PUT). */
    public static String getGraphQLComplexityURL(String baseUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/" + apiId + "/graphql-policies/complexity";
    }

    /**
     * Publisher GraphQL schema TYPE LIST: {@code /apis/{apiId}/graphql-policies/complexity/types} (GET). The
     * per-type/per-field inventory the publisher UI reads to offer complexity weights — the input to
     * {@link #getGraphQLComplexityURL}, so its content is what makes a complexity config expressible at all.
     */
    public static String getGraphQLSchemaTypeListURL(String baseUrl, String apiId) {
        return getGraphQLComplexityURL(baseUrl, apiId) + "/types";
    }

    /**
     * DevPortal GraphQL per-field complexity config: {@code /apis/{apiId}/graphql-policies/complexity} (GET only).
     * A DISTINCT plane from the publisher URL above — the devportal exposes the weights read-only to a consumer,
     * so a subscriber can see what a query will cost. Ports the devportal half of
     * {@code GraphQLQueryAnalysisTest.testRetrieveGraphQLComplexity}.
     */
    public static String getDevportalGraphQLComplexityURL(String baseUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "apis/" + apiId + "/graphql-policies/complexity";
    }

    /** DevPortal GraphQL schema TYPE LIST: {@code /apis/{apiId}/graphql-policies/complexity/types} (GET). */
    public static String getDevportalGraphQLSchemaTypeListURL(String baseUrl, String apiId) {
        return getDevportalGraphQLComplexityURL(baseUrl, apiId) + "/types";
    }

    /** Publisher API client-certificates (mutual SSL) collection: {@code /apis/{apiId}/client-certificates}. */
    public static String getClientCertificatesURL(String baseUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/" + apiId + "/client-certificates";
    }

    /**
     * Publisher client certificates for a given KEY TYPE: {@code /apis/{apiId}/client-certs/{keyType}}. This is
     * the current endpoint — the un-typed {@link #getClientCertificatesURL} POST is marked {@code deprecated} in
     * publisher-api.yaml. The key type matters to mutual SSL: a certificate uploaded under SANDBOX authorises the
     * sandbox key type, so it is part of the resource identity, not a default.
     */
    public static String getClientCertificatesByKeyTypeURL(String baseUrl, String apiId, String keyType) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/" + apiId + "/client-certs/" + keyType;
    }

    /** Publisher single API endpoint: {@code /apis/{apiId}/endpoints/{endpointId}} (GET, PUT, DELETE). */
    public static String getApiEndpointByIdURL(String baseUrl, String apiId, String endpointId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/" + apiId + "/endpoints/" + endpointId;
    }

    public static String getRevisionURL(String baseUrl, String resourceType, String resourceId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + resourceType + "/" + resourceId + "/revisions";
    }

    public static String getRevisionDeploymentURL(String baseUrl, String resourceType, String resourceId, String revisionId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + resourceType + "/" + resourceId + "/deploy-revision?revisionId=" + revisionId;
    }

    public static String getRevisionUnDeploymentURL(String baseUrl, String resourceType, String apiId, String revisionId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + resourceType + "/" + apiId + "/undeploy-revision?revisionId=" + revisionId;
    }

    public static String getRevisionRestoreURL(String baseUrl, String resourceType, String apiId, String revisionId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + resourceType + "/" + apiId + "/restore-revision?revisionId=" + revisionId;
    }

    public static String getRevisionByID(String baseUrl, String resourceType, String apiId, String revisionID) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + resourceType + "/" + apiId + "/revisions/" + revisionID;
    }

    public static String getAPISearchEndpointURL(String baseUrl, String query, Integer limit, Integer offset) {
        return getAPISearchEndpointURL(baseUrl, query, limit, offset, null);
    }

    /**
     * Builds a publisher API listing URL, optionally opting in to the additional properties of each entry.
     *
     * <p>{@code expandProperties} is the listing's opt-in for {@code additionalProperties} /
     * {@code additionalPropertiesMap}: omitted or {@code false} the listing returns both empty, {@code true}
     * populates them. Passing {@code null} leaves the parameter off the URL entirely, which is the distinct
     * "caller did not ask" case and is NOT the same request as an explicit {@code false}.
     *
     * @param baseUrl          the server base URL
     * @param query            search condition, or null for an unfiltered listing
     * @param limit            page size, or null for the server default
     * @param offset           page offset, or null for the server default
     * @param expandProperties true/false to send the parameter explicitly, null to omit it
     * @return the assembled listing URL
     */
    public static String getAPISearchEndpointURL(String baseUrl, String query, Integer limit, Integer offset,
                                                 Boolean expandProperties) {

        StringBuilder urlBuilder = new StringBuilder(baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/");

        List<String> params = new ArrayList<>();
        if (query != null && !query.isEmpty()) {
            params.add("query=" + URLEncoder.encode(query, StandardCharsets.UTF_8));
        }
        if (limit != null) {
            params.add("limit=" + limit);
        }
        if (offset != null) {
            params.add("offset=" + offset);
        }
        if (expandProperties != null) {
            params.add("expandProperties=" + expandProperties);
        }

        if (!params.isEmpty()) {
            urlBuilder.append("?").append(String.join("&", params));
        }
        return urlBuilder.toString();
    }

    /**
     * Extracts the API UUID from a Publisher search/list response when exactly one API is present.
     *
     * @param jsonPayload the JSON response payload
     * @return the API UUID if count == 1, otherwise null
     * @throws IOException if the payload cannot be parsed
     */
    public static String extractAPIUUID(String jsonPayload) throws IOException {

        JsonNode root = mapper.readTree(jsonPayload);

        JsonNode countNode = root.path("count");
        if (countNode.isInt() && countNode.asInt() == 1) {
            JsonNode list = root.path("list");
            if (list.isArray() && !list.isEmpty()) {
                JsonNode apiObj = list.get(0);
                return apiObj.path("id").asText(null);
            }
        }
        return null;
    }

    public static String getChangeLifecycleURL(String baseUrl, String resourceType, String apiId, String action,
                                               String lifecycleChecklist) {

        if (StringUtils.isBlank(apiId) || StringUtils.isBlank(action)) {
            throw new IllegalArgumentException("ID and Action must be provided.");
        }

        String idParam;
        if ("apis".equals(resourceType)) {
            idParam = "apiId";
        } else if ("mcp-servers".equals(resourceType)) {
            idParam = "mcpServerId";
        } else {
            idParam = "apiProductId";
        }

        StringBuilder urlBuilder = new StringBuilder(baseUrl)
                .append(Constants.DEFAULT_APIM_API_DEPLOYER)
                .append(resourceType)
                .append("/change-lifecycle?")
                .append(idParam).append("=")
                .append(URLEncoder.encode(apiId, StandardCharsets.UTF_8))
                .append("&action=")
                .append(URLEncoder.encode(action, StandardCharsets.UTF_8));

        // Append the lifecycleChecklist if provided
        if (lifecycleChecklist != null && !lifecycleChecklist.isBlank()) {
            String encodedChecklist = URLEncoder.encode(lifecycleChecklist, StandardCharsets.UTF_8);
            urlBuilder.append("&lifecycleChecklist=").append(encodedChecklist);
        }
        log.info("Change Lifecycle URL: " + urlBuilder);
        return urlBuilder.toString();
    }

    public static String getCreateSubscriptionURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "subscriptions";
    }

    public static String getSubscriptionURL(String baseUrl, String subscriptionId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "subscriptions/" + subscriptionId;
    }

    public static String getAllSubscriptionsURL(String baseUrl, String apiId, String applicationId, String groupId,
                                                Integer offset, Integer limit) {

        if (StringUtils.isBlank(apiId) && StringUtils.isBlank(applicationId)) {
            throw new IllegalArgumentException("Either apiId or applicationId must be provided.");
        }

        StringBuilder urlBuilder = new StringBuilder(baseUrl + Constants.DEFAULT_DEVPORTAL + "subscriptions");

        List<String> params = new ArrayList<>();
        if (StringUtils.isNotBlank(apiId)) {
            params.add("apiId=" + URLEncoder.encode(apiId, StandardCharsets.UTF_8));
        }
        if (StringUtils.isNotBlank(applicationId)) {
            params.add("applicationId=" + URLEncoder.encode(applicationId, StandardCharsets.UTF_8));
        }
        if (StringUtils.isNotBlank(groupId)) {
            params.add("groupId=" + URLEncoder.encode(groupId, StandardCharsets.UTF_8));
        }
        if (offset != null) {
            params.add("offset=" + offset);
        }
        if (limit != null) {
            params.add("limit=" + limit);
        }
        urlBuilder.append("?").append(String.join("&", params));
        return urlBuilder.toString();
    }

    /** Admin — list applications owned by a given user (owner search). */
    public static String getAdminApplicationsByOwnerURL(String baseUrl, String owner) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "applications?user="
                + URLEncoder.encode(owner, StandardCharsets.UTF_8);
    }

    /**
     * Publisher — force-change a subscription's business plan (validates the plan; POST, query params).
     * The plan parameter is named {@code businessPlan} (publisher-api.yaml, operation
     * {@code changeSubscriptionBusinessPlan}). It was previously sent as {@code throttlingPolicy}, which the
     * operation does not declare — so the required parameter was ALWAYS absent and the endpoint always answered
     * 400 "changeSubscriptionBusinessPlan.arg1: must not be null", making every 400 assertion against it pass for
     * the wrong reason. Keep the name in step with the spec.
     */
    public static String getChangeSubscriptionBusinessPlanURL(String baseUrl, String subscriptionId, String plan) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "subscriptions/change-business-plan?subscriptionId="
                + URLEncoder.encode(subscriptionId, StandardCharsets.UTF_8) + "&businessPlan="
                + URLEncoder.encode(plan, StandardCharsets.UTF_8);
    }

    /** Admin — search applications by name (the admin /applications endpoint's {@code name} query param). */
    public static String getAdminApplicationsByNameURL(String baseUrl, String name) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "applications?name="
                + URLEncoder.encode(name, StandardCharsets.UTF_8);
    }

    /** Publisher — upload (POST, multipart) / download (GET) an API's thumbnail image. */
    public static String getThumbnailURL(String baseUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/" + apiId + "/thumbnail";
    }

    /** Publisher — import an API from an OpenAPI definition or archive (POST, multipart {@code file}). */
    public static String getImportOpenAPIURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/import-openapi";
    }

    /** Publisher — validate a system role by name. The path segment is URL-safe base64 WITHOUT padding:
     *  a literal '=' pad in the path breaks the auth-filter's resource match (→ 401). */
    public static String getValidateRoleURL(String baseUrl, String role) {
        String encoded = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(role.getBytes(StandardCharsets.UTF_8));
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "roles/" + encoded;
    }

    /** Publisher — generate the inline mock implementation script for an API (POST). */
    public static String getGenerateMockScriptsURL(String baseUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/" + apiId + "/generate-mock-scripts";
    }

    /** Publisher — retrieve the generated inline mock implementation script for an API (GET). */
    public static String getGeneratedMockScriptsURL(String baseUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/" + apiId + "/generated-mock-scripts";
    }

    public static String getAPILifecycleStateURL(String baseUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/" + apiId + "/lifecycle-state";
    }

    /** Publisher — retrieve the authoritative lifecycle state of an API product (GET). */
    public static String getAPIProductLifecycleStateURL(String baseUrl, String apiProductId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "api-products/" + apiProductId + "/lifecycle-state";
    }

    /** Publisher — the lifecycle audit-trail / state-transition history of an API (GET). */
    public static String getAPILifecycleHistoryURL(String baseUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/" + apiId + "/lifecycle-history";
    }

    public static String getApplicationCreateURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "applications";
    }

    public static String getApplicationSearchURL(String baseUrl, String applicationName) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "applications?query=" + URLEncoder.encode(applicationName, StandardCharsets.UTF_8);
    }

    public static String getApiSearchURL(String baseUrl, String query) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "apis?query=" + URLEncoder.encode(query, StandardCharsets.UTF_8);
    }

    /** Publisher REST — content/attribute search over APIs: {@code /apis?query=} (the publisher-plane search that
     *  respects access-control roles). Used for the description / document-content / access-control search cases. */
    public static String getPublisherApiSearchURL(String baseUrl, String query) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis?query="
                + URLEncoder.encode(query, StandardCharsets.UTF_8);
    }

    /**
     * UNIFIED SEARCH — {@code /search?query=} on the given plane. A DIFFERENT endpoint from
     * {@link #getApiSearchURL}/{@link #getPublisherApiSearchURL} and not interchangeable with them: {@code /apis}
     * returns an {@code APIListDTO} (APIs only), whereas {@code /search} returns a {@code SearchResultList} of
     * MIXED types — {@code APISearchResult} and {@code DocumentSearchResult} — and is the only surface that can
     * report a match inside a DOCUMENT's content. Its OAS tag is literally "Unified Search", summarised
     * "Retrieve/Search APIs and API Documents by Content".
     *
     * <p>Getting this wrong is why document-content search was once recorded here as unavailable on this build: the
     * probes went to {@code /apis?query=}, where a document match CANNOT appear because the response carries API
     * objects. Zero results there is correct behaviour, not a defect. Legacy searched the right place all along —
     * {@code RestAPIStoreImpl/RestAPIPublisherImpl.searchAPIs} call {@code unifiedSearchApi.searchGetWithHttpInfo}.
     *
     * @param plane {@code "devportal"} or {@code "publisher"}
     */
    public static String getUnifiedSearchURL(String baseUrl, String plane, String query) {

        String prefix;
        switch (plane) {
            case "devportal":
                prefix = Constants.DEFAULT_DEVPORTAL;
                break;
            case "publisher":
                prefix = Constants.DEFAULT_APIM_API_DEPLOYER;
                break;
            default:
                throw new IllegalArgumentException("Unknown search plane '" + plane
                        + "' (expected devportal | publisher)");
        }
        return baseUrl + prefix + "search?query=" + URLEncoder.encode(query, StandardCharsets.UTF_8);
    }

    public static String getDevportalApiDetailURL(String baseUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "apis/" + apiId;
    }

    /** DevPortal — the topics a streaming (async) API exposes: {@code /apis/{apiId}/topics} (GET). One entry per
     *  async operation, so an SSE/WebSub API declaring a single {@code /*} SUBSCRIBE operation reports count 1. */
    public static String getDevportalApiTopicsURL(String baseUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "apis/" + apiId + "/topics";
    }

    /**
     * DevPortal — the unfiltered API LIST ({@code /apis}), i.e. the marketplace listing a consumer browses. A
     * DISTINCT visibility surface from {@link #getDevportalApiDetailURL}: an API can be excluded from the detail
     * view and still leak in the listing (or vice versa), so organization/role visibility must be asserted on
     * both. The search variant ({@link #getApiSearchURL}) filters by query and is not the same read.
     *
     * <p>Combined with the {@code X-WSO2-Tenant} header this is also the cross-tenant discovery listing — an
     * ALL_TENANTS API published in another tenant is visible here.
     */
    public static String getDevportalApisURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "apis";
    }

    /** DevPortal — list the key managers of a tenant: {@code /key-managers} (GET). With the {@code X-WSO2-Tenant}
     *  header this returns another tenant's key managers (the cross-tenant KM-listing facet). Distinct from the
     *  admin-plane {@link #getKeyManagersURL(String)} used for KM registration CRUD. */
    public static String getDevportalKeyManagersURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "key-managers";
    }

    /** DevPortal — list the throttling policies of a level: {@code /throttling-policies/{application|subscription}}
     *  (GET). This is the CONSUMER-facing policy listing (the plans an application create may choose from),
     *  distinct from the publisher-plane {@link #getThrottlingPoliciesByTypeURL(String, String)} and the admin-plane
     *  CRUD URLs. With the {@code X-WSO2-Tenant} header it returns ANOTHER tenant's policies — the cross-tenant
     *  policy-visibility facet, which must never leak the calling tenant's own policies. */
    public static String getDevportalThrottlingPoliciesURL(String baseUrl, String policyLevel) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "throttling-policies/" + policyLevel;
    }

    /** DevPortal — an API's document metadata: {@code /apis/{apiId}/documents/{docId}} (GET). Visibility-gated. */
    public static String getDevportalApiDocumentURL(String baseUrl, String apiId, String documentId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "apis/" + apiId + "/documents/" + documentId;
    }

    /** DevPortal — an API document's content: {@code /apis/{apiId}/documents/{docId}/content} (GET). */
    public static String getDevportalApiDocumentContentURL(String baseUrl, String apiId, String documentId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "apis/" + apiId + "/documents/" + documentId + "/content";
    }

    /** DevPortal — an API's OpenAPI definition: {@code /apis/{apiId}/swagger} (GET). Visibility-gated. */
    public static String getDevportalApiSwaggerURL(String baseUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "apis/" + apiId + "/swagger";
    }

    /** DevPortal Swagger for a named gateway environment: {@code /apis/{apiId}/swagger?environmentName=...}. */
    public static String getDevportalApiSwaggerURL(String baseUrl, String apiId, String environmentName) {
        return getDevportalApiSwaggerURL(baseUrl, apiId) + "?environmentName="
                + java.net.URLEncoder.encode(environmentName, java.nio.charset.StandardCharsets.UTF_8);
    }

    public static String getApiDocumentsURL(String baseUrl, String resourceId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "apis/" + resourceId + "/documents";
    }

    /** Publisher WSDL-definition endpoint: {@code /apis/{apiId}/wsdl} (GET) — the WSDL of a WSDL-imported API. */
    public static String getWsdlOfApiURL(String baseUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/" + apiId + "/wsdl";
    }

    /** DevPortal WSDL-download endpoint: {@code /apis/{apiId}/wsdl?environmentName=} (GET) — downloads the
     *  deployed API's WSDL from the store for a given gateway environment. */
    public static String getDevPortalWsdlOfApiURL(String baseUrl, String apiId, String environmentName) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "apis/" + apiId + "/wsdl?environmentName="
                + URLEncoder.encode(environmentName, StandardCharsets.UTF_8);
    }

    /**
     * DevPortal client-SDK generation endpoint: {@code /apis/{apiId}/sdks/{language}} (GET). Returns a
     * downloadable client-SDK zip for the given supported language. Ports the legacy
     * {@code restAPIStore.generateSDKUpdated} (SdKsApi#apisApiIdSdksLanguageGet).
     */
    public static String getApiSdkURL(String baseUrl, String apiId, String language) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "apis/" + apiId + "/sdks/" + language;
    }

    public static String getApplicationEndpointURL(String baseUrl, String applicationId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "applications/" + applicationId;
    }

    public static String getGenerateApplicationKeysURL(String baseUrl, String applicationId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "applications/" + applicationId + "/generate-keys";
    }

    /** DevPortal — reset (clear) an application's throttle counters so a throttled invocation succeeds again. */
    public static String getResetThrottlePolicyURL(String baseUrl, String applicationId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "applications/" + applicationId + "/reset-throttle-policy";
    }

    /** DevPortal — regenerate (rotate) the consumer secret of an application's key mapping (by key-mapping id). */
    public static String getRegenerateConsumerSecretURL(String baseUrl, String applicationId, String keyMappingId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "applications/" + applicationId + "/oauth-keys/"
                + keyMappingId + "/regenerate-secret";
    }

    public static String getApplicationAllKeys(String baseUrl, String applicationId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "applications/" + applicationId + "/oauth-keys";
    }

    /** DevPortal — map a pre-existing (BYO) OAuth client's consumer key/secret to an application. */
    public static String getMapKeysURL(String baseUrl, String applicationId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "applications/" + applicationId + "/map-keys";
    }

    /** DevPortal — clean up an application's key registration for a key mapping (after a failed/partial key-gen). */
    public static String getCleanupRegistrationURL(String baseUrl, String applicationId, String keyMappingId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "applications/" + applicationId + "/oauth-keys/"
                + keyMappingId + "/clean-up";
    }

    public static String getGenerateApplicationSecretURL(String baseUrl, String applicationId, String keyMappingId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "applications/" + applicationId + "/oauth-keys/" +
                keyMappingId + "/generate-secret";
    }

    public static String getAllApplicationSecretsURL(String baseUrl, String applicationId, String keyMappingId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "applications/" + applicationId + "/oauth-keys/" +
                keyMappingId + "/secrets";
    }

    public static String getRevokeApplicationSecretURL(String baseUrl, String applicationId, String keyMappingId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "applications/" + applicationId + "/oauth-keys/" +
                keyMappingId + "/revoke-secret";
    }

    public static String getGenerateApplicationTokenURL(String baseUrl, String applicationId, String keyMappingId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "applications/" + applicationId + "/oauth-keys/" +
                keyMappingId + "/generate-token";
    }

    /**
     * DevPortal — generate an application API key for a given KEY TYPE
     * ({@code applications/{id}/api-keys/{keyType}/generate}). The key type is part of the path, and the gateway
     * routes a SANDBOX api key to the API's sandbox endpoint, so it cannot be defaulted away.
     */
    public static String getGenerateAPIKeyURL(String baseUrl, String applicationId, String keyType) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "applications/" + applicationId + "/api-keys/" + keyType
                + "/generate";
    }

    /** DevPortal — revoke an application API key ({@code applications/{id}/api-keys/PRODUCTION/revoke}). */
    public static String getRevokeAPIKeyURL(String baseUrl, String applicationId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "applications/" + applicationId + "/api-keys/PRODUCTION/revoke";
    }

    /** DevPortal — list an application's API keys ({@code applications/{id}/api-keys/PRODUCTION}); carries keyUUID. */
    public static String getListAPIKeysURL(String baseUrl, String applicationId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "applications/" + applicationId + "/api-keys/PRODUCTION";
    }

    /**
     * DevPortal — one application key mapping ({@code applications/{id}/oauth-keys/{keyMappingId}}). The same
     * resource serves PUT (update) and DELETE (remove the keys), so both callers share this builder rather
     * than each assembling the path.
     *
     * <p>Not to be confused with {@link #getCleanupRegistrationURL}: {@code clean-up} discards APIM's
     * key-mapping record for a partial/failed registration, whereas DELETE here is the real "delete keys"
     * operation the DevPortal UI performs.
     */
    public static String getOAuthKeyURL(String baseUrl, String applicationId, String keyMappingId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "applications/" + applicationId + "/oauth-keys/" + keyMappingId;
    }

    public static String getAPIInvocationURL(String baseGatewayUrl, String resourcePath, String tenantDomain) {
        return Constants.SUPER_TENANT_DOMAIN.equals(tenantDomain)
                ? baseGatewayUrl + resourcePath
                : baseGatewayUrl + "/t/" + tenantDomain + "/" + resourcePath;
    }

    public static String getAPIArtifactDeployedInGatewayURL(String baseUrl, String apiName, String version,
                                                            String tenantDomain) {
        return baseUrl + Constants.GATEWAY + "api-artifact?apiName=" + URLEncoder.encode(apiName,
                StandardCharsets.UTF_8) + "&version=" + URLEncoder.encode(version, StandardCharsets.UTF_8) +
                "&tenantDomain=" + URLEncoder.encode(tenantDomain, StandardCharsets.UTF_8);
    }

    public static String getGatewayHealthCheckURL(String baseUrl) {
        return baseUrl + Constants.GATEWAY + "server-startup-healthcheck";
    }

    public static String getRevisionDeployments(String baseUrl, String resourceType, String resourceId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + resourceType + "/" + resourceId + "/revisions?query=deployed:true";
    }

    public static String getTenantMgtAdminServiceURL(String baseUrl) {
        return baseUrl + "services/TenantMgtAdminService";
    }

    public static String getMultipleCredentialsUserAdminServiceURL(String baseUrl) {
        return baseUrl + "services/UserAdmin";
    }

    public static String getRemoteUserStoreManagerServiceURL(String baseUrl) {
        return baseUrl + "services/RemoteUserStoreManagerService";
    }

    /** Carbon UserStoreConfigAdminService SOAP endpoint (add/remove a secondary user store at runtime). */
    public static String getUserStoreConfigAdminServiceURL(String baseUrl) {
        return baseUrl + "services/UserStoreConfigAdminService";
    }

    /** Carbon admin SOAP service — claim metadata management (OIDC external-claim mappings). */
    public static String getClaimMetadataManagementServiceURL(String baseUrl) {
        return baseUrl + "services/ClaimMetadataManagementService";
    }

    /** Carbon admin SOAP service — OAuth admin (OIDC scope-to-claim mappings). */
    public static String getOAuthAdminServiceURL(String baseUrl) {
        return baseUrl + "services/OAuthAdminService";
    }

    /** Carbon admin SOAP service — identity application management (service-provider get/update). */
    public static String getIdentityApplicationManagementServiceURL(String baseUrl) {
        return baseUrl + "services/IdentityApplicationManagementService";
    }

    /**
     * Carbon admin SOAP service — registry resource admin. The only interface for reading/writing the
     * governance-registry {@code workflow-extensions.xml} that selects the workflow executors (Simple = auto,
     * Approval = manual). Used by the approval-workflow setup/teardown to flip executors and restore them.
     */
    public static String getResourceAdminServiceURL(String baseUrl) {
        return baseUrl + "services/ResourceAdminService";
    }

    /**
     * Admin workflows list endpoint filtered by workflow type (e.g. {@code AM_APPLICATION_CREATION},
     * {@code AM_SUBSCRIPTION_CREATION}, {@code AM_API_STATE}). Returns the pending tasks of that type,
     * each carrying a {@code referenceId} and a {@code properties} map (applicationName/apiName/...).
     */
    public static String getWorkflowsByTypeURL(String baseUrl, String workflowType) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "workflows?workflowType="
                + URLEncoder.encode(workflowType, StandardCharsets.UTF_8);
    }

    /** Admin single-workflow-by-external-reference endpoint (GET returns 404 once the task is cleaned up). */
    public static String getWorkflowByReferenceURL(String baseUrl, String externalWorkflowReference) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "workflows/"
                + URLEncoder.encode(externalWorkflowReference, StandardCharsets.UTF_8);
    }

    /** Admin approve/reject endpoint — POST {@code {"status":"APPROVED"|"REJECTED","description":"..."}}. */
    public static String getUpdateWorkflowStatusURL(String baseUrl, String workflowReferenceId) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "workflows/update-workflow-status?workflowReferenceId="
                + URLEncoder.encode(workflowReferenceId, StandardCharsets.UTF_8);
    }

    public static String getNewAPIVersionURL(String baseUrl, String resourceType, String newVersion, Boolean defaultVersion, String apiId) {

        String endpointPath;
        String idParameterName;

        if ("api-products".equals(resourceType)) {
            endpointPath = "/copy-api-products";
            idParameterName = "apiProductId";
        } else {
            // Default to APIs
            endpointPath = "/copy-api";
            idParameterName = "apiId";
        }

        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + resourceType + endpointPath +
                "?newVersion=" + URLEncoder.encode(newVersion, StandardCharsets.UTF_8) +
                "&defaultVersion=" + defaultVersion +
                "&" + idParameterName + "=" + URLEncoder.encode(apiId, StandardCharsets.UTF_8);
    }

    public static String getAPIDocuments(String baseUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/" + apiId + "/documents";
    }

    public static String getAPIDocument(String baseUrl, String apiId, String documentId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/" + apiId + "/documents/" + documentId;
    }

    public static String getAPIDocumentContent(String baseUrl, String apiId, String documentId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/" + apiId + "/documents/" + documentId + "/content";
    }

    /**
     * Resolves the REST-API base path for a plane: {@code "publisher"} → the publisher deployer path,
     * {@code "devportal"} → the devportal path. Comments and (the read side of) ratings exist on BOTH planes, so
     * the comment/rating URL builders take a plane so a scenario can exercise the same resource from either portal.
     */
    private static String planeBase(String plane) {
        return "publisher".equals(plane) ? Constants.DEFAULT_APIM_API_DEPLOYER : Constants.DEFAULT_DEVPORTAL;
    }

    /** Comments collection for an API on the given plane: {@code /apis/{apiId}/comments} (GET list, POST add). */
    public static String getAPIComments(String baseUrl, String plane, String apiId) {
        return baseUrl + planeBase(plane) + "apis/" + apiId + "/comments";
    }

    /** Comments collection with pagination (limit/offset) for listing root comments. */
    public static String getAPIComments(String baseUrl, String plane, String apiId, int limit, int offset) {
        return getAPIComments(baseUrl, plane, apiId) + "?limit=" + limit + "&offset=" + offset;
    }

    /** Add-reply URL: POST {@code /apis/{apiId}/comments?replyTo={parentId}} (the reply param is named replyTo). */
    public static String getAPIReplyToComment(String baseUrl, String plane, String apiId, String parentCommentId) {
        return getAPIComments(baseUrl, plane, apiId) + "?replyTo="
                + URLEncoder.encode(parentCommentId, StandardCharsets.UTF_8);
    }

    /** Single comment: {@code /apis/{apiId}/comments/{commentId}} (GET, PATCH edit, DELETE). */
    public static String getAPIComment(String baseUrl, String plane, String apiId, String commentId) {
        return getAPIComments(baseUrl, plane, apiId) + "/" + commentId;
    }

    /** Single comment with reply pagination: {@code ?replyLimit=&replyOffset=} (GET the comment plus its replies). */
    public static String getAPIComment(String baseUrl, String plane, String apiId, String commentId, int replyLimit,
                                       int replyOffset) {
        return getAPIComment(baseUrl, plane, apiId, commentId) + "?replyLimit=" + replyLimit + "&replyOffset="
                + replyOffset;
    }

    /** Replies collection of a comment with pagination: {@code /apis/{apiId}/comments/{commentId}/replies}. */
    public static String getAPICommentReplies(String baseUrl, String plane, String apiId, String commentId, int limit,
                                              int offset) {
        return getAPIComment(baseUrl, plane, apiId, commentId) + "/replies?limit=" + limit + "&offset=" + offset;
    }

    /** DevPortal per-user rating for an API: {@code /apis/{apiId}/user-rating} (GET, PUT add/update, DELETE). */
    public static String getAPIUserRating(String baseUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "apis/" + apiId + "/user-rating";
    }

    public static String getSubscriptionBlockingURL(String baseUrl, String subscriptionID) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "subscriptions/block-subscription?subscriptionId=" + subscriptionID + "&blockState=BLOCKED";
    }

    public static String getSubscriptionUnBlockingURL(String baseUrl, String subscriptionID) {
        // unblock-subscription takes only subscriptionId (per publisher-api.yaml); blockState is a
        // block-subscription param and is ignored here, so it is intentionally omitted.
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "subscriptions/unblock-subscription?subscriptionId=" + subscriptionID;
    }

    public static String getSubscriptions(String baseUrl, String resourceID) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "subscriptions?apiId=" + resourceID;
    }

    public static String getAPIScopes(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "scopes";
    }

    public static String getAPIScopesById(String baseUrl, String scopeId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "scopes/" + scopeId;
    }

    /**
     * Fetches a list resource ({@code {"list":[...]}}) via the RAW client and returns the {@code idField} of
     * the first entry whose {@code name} equals {@code name} — the shared primitive for resolving a create
     * whose response was lost mid-flight, so the caller registers/adopts the survivor instead of blindly
     * re-POSTing a non-idempotent create (or silently orphaning it when the retry uses fresh names). Raw
     * client on purpose: this is an intermediate read that must not clobber the step's published
     * {@code httpResponse}. Returns {@code null} when no entry matches, the response is not a 2xx-with-body,
     * or the call/parse fails — callers treat every null as "not created" and retry or fail loudly on their
     * own POST path.
     */
    public static String findIdByNameInListResponse(String listUrl, Map<String, String> headers,
                                                    String name, String idField) {
        try {
            HttpResponse resp = SimpleHTTPClient.getInstance().doGet(listUrl, headers);
            if (resp != null && resp.getResponseCode() == 200 && resp.getData() != null
                    && !resp.getData().isBlank()) {
                JSONArray list = new JSONObject(resp.getData()).optJSONArray("list");
                for (int i = 0; list != null && i < list.length(); i++) {
                    JSONObject entry = list.getJSONObject(i);
                    if (name.equals(entry.optString("name"))) {
                        return entry.getString(idField);
                    }
                }
            }
        } catch (IOException | JSONException lookupFailure) {
            // treated as not-found — the caller retries the create or fails loudly on its POST path
        }
        return null;
    }

    /** Publisher — retrieve (GET) or update (PUT multipart {@code schemaDefinition}) a GraphQL API's schema. */
    public static String getGraphQLSchemaOfApiURL(String baseUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/" + apiId + "/graphql-schema";
    }

    /** Publisher — validate a GraphQL schema (POST multipart {@code file}). */
    public static String getValidateGraphQLSchemaURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/validate-graphql-schema";
    }

    public static String getGraphQLSchema(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/import-graphql-schema";
    }

    public static String getAPIProvider(String baseUrl, String apiId, String providerName) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "apis/" + apiId + "/change-provider?provider=" + providerName;
    }

    /**
     * Publisher — list the SOAP-to-REST conversion (resource policy) sequences of one resource path/verb.
     * {@code sequenceType} is {@code in} or {@code out}; the id may be an API id OR a revision UUID (a revision's
     * sequences are read through the same path). Narrows the sequence-wide
     * {@link #getApiResourcePoliciesURL(String, String, String)} rather than rebuilding the path, so the endpoint
     * is spelled in exactly one place.
     */
    public static String getApiResourcePoliciesURL(String baseUrl, String apiId, String sequenceType,
                                                  String resourcePath, String verb) {
        return getApiResourcePoliciesURL(baseUrl, apiId, sequenceType)
                + "&resourcePath=" + urlEncode(resourcePath) + "&verb=" + urlEncode(verb);
    }

    public static String getProductSearchEndpointURL(String baseUrl, String productName) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "api-products?query=" + productName;
    }

    /**
     * Publisher REST — the UNFILTERED API-product listing with an explicit page-size {@code limit}
     * ({@code /api-products?limit=}). Needed to assert a product's presence in the listing: the
     * {@code ?query=<name>} search form goes through the artifact index and answers {@code total: 0} for a
     * just-created product, so listing-membership checks must page the plain collection instead.
     */
    public static String getApiProductListURL(String baseUrl, int limit) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "api-products?limit=" + limit;
    }

    /** DevPortal — the UNFILTERED API listing with an explicit page-size {@code limit} ({@code /apis?limit=}). */
    public static String getDevportalApiListURL(String baseUrl, int limit) {
        return getDevportalApiListURL(baseUrl, limit, 0);
    }

    /** As above, at an explicit {@code offset} — so a caller can walk every page of a listing, not just the first. */
    public static String getDevportalApiListURL(String baseUrl, int limit, int offset) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "apis?limit=" + limit + "&offset=" + offset;
    }

    public static String getCommonPolicy(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "operation-policies";
    }

    /** Publisher REST — a single common operation policy by id (GET/DELETE). */
    public static String getCommonPolicyById(String baseUrl, String policyId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "operation-policies/" + policyId;
    }

    /** Publisher REST — export a common operation policy by name/version to a zip ({@code format} = yaml|json). */
    public static String getCommonPolicyExportURL(String baseUrl, String name, String version, String format) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "operation-policies/export?name="
                + URLEncoder.encode(name, StandardCharsets.UTF_8) + "&version="
                + URLEncoder.encode(version, StandardCharsets.UTF_8) + "&format="
                + URLEncoder.encode(format, StandardCharsets.UTF_8);
    }

    /** Publisher REST — import a common operation policy from a zip (POST multipart field {@code fileName}). */
    public static String getCommonPolicyImportURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "operation-policies/import";
    }

    /** Publisher REST API — export an API as an archive (GET, returns a zip). */
    public static String getApiExportURL(String baseUrl, String apiId, String format) {
        return getResourceExportURL(baseUrl, "apis", apiId, format);
    }

    /** Publisher REST — export an API or MCP server using its resource-specific identifier parameter. */
    public static String getResourceExportURL(String baseUrl, String resourceType, String id, String format) {
        String idParameter = switch (resourceType) {
            case "apis" -> "apiId";
            case "mcp-servers" -> "mcpServerId";
            default -> throw new IllegalArgumentException("Unsupported export resource: " + resourceType);
        };
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + resourceType + "/export?" + idParameter + "="
                + URLEncoder.encode(id, StandardCharsets.UTF_8) + "&format="
                + URLEncoder.encode(format, StandardCharsets.UTF_8);
    }

    /** Publisher REST API — import an API archive (POST multipart with the zip as the "file" part). */
    public static String getApiArchiveImportURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/import";
    }

    /**
     * Publisher REST API — export an API product as an archive, addressed by name/version/provider (GET, returns a
     * zip). Products have no export-by-id form.
     */
    public static String getApiProductExportURL(String baseUrl, String name, String version, String provider,
                                                String format) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "api-products/export?name="
                + URLEncoder.encode(name, StandardCharsets.UTF_8) + "&version="
                + URLEncoder.encode(version, StandardCharsets.UTF_8) + "&providerName="
                + URLEncoder.encode(provider, StandardCharsets.UTF_8) + "&format="
                + URLEncoder.encode(format, StandardCharsets.UTF_8);
    }

    /**
     * Publisher REST API — import an API product archive (POST multipart, the zip as the "file" part). The
     * archive's provider is kept and its dependent APIs are neither imported nor updated, so only the product
     * itself is under test.
     */
    public static String getApiProductImportURL(String baseUrl, boolean overwriteAPIProduct) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "api-products/import?preserveProvider=true"
                + "&importAPIs=false&overwriteAPIs=false&overwriteAPIProduct=" + overwriteAPIProduct;
    }

    /**
     * Gateway internal REST API — the in-memory API info the gateway holds for a deployed API or API product
     * ({@code api/am/gateway/v2/apis/{apiId}?tenantDomain=}, Basic admin auth): its context, API-level policy and
     * the per-resource {@code urlMappings} (auth scheme, rate limit, scopes) the gateway enforces. 404 once the
     * gateway holds nothing for the id.
     */
    public static String getGatewayApiInfoURL(String baseUrl, String apiId, String tenantDomain) {
        return baseUrl + Constants.GATEWAY + "apis/" + URLEncoder.encode(apiId, StandardCharsets.UTF_8)
                + "?tenantDomain=" + URLEncoder.encode(tenantDomain, StandardCharsets.UTF_8);
    }

    /** Publisher REST API — upload a custom Synapse sequence backend for an API (PUT multipart: sequence + type). */
    public static String getSequenceBackendURL(String baseUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/" + apiId + "/sequence-backend";
    }

    /** Publisher REST API — import an API from a WSDL (POST multipart: file + additionalProperties + type). */
    public static String getImportWsdlURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/import-wsdl";
    }

    /** DevPortal — the tenant tag cloud (high limit so a full tag cloud is returned in one page). */
    public static String getTagsURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "tags?limit=200";
    }

    /** DevPortal — search APIs with an explicit page-size {@code limit} (to prove the page cap). */
    public static String getApiSearchURLWithLimit(String baseUrl, String query, int limit) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "apis?limit=" + limit + "&query="
                + URLEncoder.encode(query, StandardCharsets.UTF_8);
    }

    public static String getAPISpecificPolicy(String baseUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/" + apiId + "/operation-policies";
    }

    public static String getAPISpecificPolicyById(String baseUrl, String apiId, String policyId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/" + apiId + "/operation-policies/" + policyId;
    }

    public static String getGlobalPolicy(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "gateway-policies";
    }

    public static String getGlobalPolicyDeploy(String baseUrl, String policyMappingId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "gateway-policies/" + policyMappingId + "/deploy";
    }

    /** Publisher REST API — create an MCP server by proxying a third-party MCP server (POST, JSON {@code url}). */
    public static String getMCPServerProxyURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "mcp-servers/generate-from-mcp-server";
    }

    /** Publisher REST API — create an MCP server from an OpenAPI definition (POST, multipart file). */
    public static String getMCPServerFromOpenAPIURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "mcp-servers/generate-from-openapi";
    }

    /** Publisher REST API — create an MCP server from an existing API (POST, JSON MCPServer body). */
    public static String getMCPServerFromAPIURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "mcp-servers/generate-from-api";
    }

    /** Publisher REST API — a single MCP server by id (get/delete). */
    public static String getMCPServerByIdURL(String baseUrl, String mcpServerId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "mcp-servers/" + mcpServerId;
    }

    /**
     * DevPortal — the MCP-server listing ({@code /mcp-servers?limit=}). MCP servers have their OWN devportal
     * collection: they are NOT returned by {@code /apis}, and {@code /apis/{mcpId}} 404s (verified live), so a
     * consumer discovers a published MCP server only here.
     */
    public static String getDevportalMcpServerListURL(String baseUrl, int limit) {
        return getDevportalMcpServerListURL(baseUrl, limit, 0);
    }

    /** As above, at an explicit {@code offset} — so a caller can walk every page of a listing, not just the first. */
    public static String getDevportalMcpServerListURL(String baseUrl, int limit, int offset) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "mcp-servers?limit=" + limit + "&offset=" + offset;
    }

    /** DevPortal — a single MCP server by id ({@code /mcp-servers/{id}}). */
    public static String getDevportalMcpServerDetailURL(String baseUrl, String mcpServerId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "mcp-servers/" + mcpServerId;
    }

    /** Publisher REST API — an MCP server's backend endpoints collection {@code /mcp-servers/{id}/backends} (GET). */
    public static String getMCPServerBackendsURL(String baseUrl, String mcpServerId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "mcp-servers/" + mcpServerId + "/backends";
    }

    /** Publisher REST API — a single MCP server backend endpoint by id (GET, PUT). */
    public static String getMCPServerBackendByIdURL(String baseUrl, String mcpServerId, String backendId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "mcp-servers/" + mcpServerId + "/backends/" + backendId;
    }

    /** Admin REST API — AI service providers (list/create). */
    public static String getAIServiceProvidersURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "ai-service-providers";
    }

    /** Publisher REST API — AI service providers of the caller's organization (list). */
    public static String getPublisherAIServiceProvidersURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "ai-service-providers";
    }

    /** Admin REST API — a single AI service provider by id (get/update/delete). */
    public static String getAIServiceProviderByIdURL(String baseUrl, String providerId) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "ai-service-providers/" + providerId;
    }

    /** Publisher REST API — an AI service provider's model list ({@code /ai-service-providers/{id}/models}). */
    public static String getAIServiceProviderModelsURL(String baseUrl, String providerId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "ai-service-providers/" + providerId + "/models";
    }

    /**
     * Publisher REST API — an AI service provider's OpenAPI definition
     * ({@code /ai-service-providers/{id}/api-definition}). This is the definition an AIAPI bound to that provider
     * is imported from, so a built-in provider's shipped OAS reaches the test without being copied into a fixture.
     */
    public static String getAIServiceProviderApiDefinitionURL(String baseUrl, String providerId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "ai-service-providers/" + providerId
                + "/api-definition";
    }

    /** Admin REST API — application throttling policies (create/list). */
    public static String getApplicationThrottlingPoliciesURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "throttling/policies/application";
    }

    /** Admin REST API — a single application throttling policy by id (get/update/delete). */
    public static String getApplicationThrottlingPolicyByIdURL(String baseUrl, String policyId) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "throttling/policies/application/" + policyId;
    }

    /** Admin REST API — subscription throttling policies (create/list). */
    public static String getSubscriptionThrottlingPoliciesURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "throttling/policies/subscription";
    }

    /** Admin REST API — a single subscription throttling policy by id (get/update/delete). */
    public static String getSubscriptionThrottlingPolicyByIdURL(String baseUrl, String policyId) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "throttling/policies/subscription/" + policyId;
    }

    /** Admin REST API — advanced (API-level) throttling policies (create/list). */
    public static String getAdvancedThrottlingPoliciesURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "throttling/policies/advanced";
    }

    /** Admin REST API — a single advanced throttling policy by id (get/update/delete). */
    public static String getAdvancedThrottlingPolicyByIdURL(String baseUrl, String policyId) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "throttling/policies/advanced/" + policyId;
    }

    /** Admin REST API — throttling policies of a given type (create/list): {@code application|subscription|advanced|custom}. */
    public static String getThrottlingPoliciesByTypeURL(String baseUrl, String policyType) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "throttling/policies/" + policyType;
    }

    /** Admin REST API — a single throttling policy of a given type by id (get/update/delete). */
    public static String getThrottlingPolicyByTypeURL(String baseUrl, String policyType, String policyId) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "throttling/policies/" + policyType + "/" + policyId;
    }

    /**
     * Admin REST API — throttling-policy search across ALL policy types at once ({@code ?query=type:all}), the
     * only endpoint that returns application, subscription and advanced policies in one list; the per-type
     * collection URLs above cannot express that.
     */
    public static String getThrottlingPolicySearchURL(String baseUrl, String query) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "throttling/policies/search?query=" + urlEncode(query);
    }

    /** Admin REST API — gateway environments (create/list). */
    public static String getEnvironmentsURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "environments";
    }

    /** Admin REST API — a single gateway environment by id (get/update/delete). */
    public static String getEnvironmentByIdURL(String baseUrl, String environmentId) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "environments/" + environmentId;
    }

    public static String getPlatformGatewaysURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "gateways";
    }

    public static String getPlatformGatewayByIdURL(String baseUrl, String gatewayId) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "gateways/" + gatewayId;
    }

    /** Admin REST API — the gateway instances of an environment. */
    public static String getEnvironmentGatewaysURL(String baseUrl, String environmentId) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "environments/" + environmentId + "/gateways";
    }

    /** Admin REST API — organizations collection (list/create). */
    public static String getOrganizationsURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "organizations";
    }

    /** Admin REST API — a single organization by id (get/update/delete). */
    public static String getOrganizationByIdURL(String baseUrl, String organizationId) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "organizations/" + organizationId;
    }

    /** Admin REST API — tenant configuration (get/update). */
    public static String getTenantConfigURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "tenant-config";
    }

    /** Admin REST API — tenant configuration JSON schema (get). */
    public static String getTenantConfigSchemaURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "tenant-config-schema";
    }

    /** Admin REST API — system-scope role-alias mappings (get/put). */
    public static String getRoleAliasesURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "system-scopes/role-aliases";
    }

    /**
     * Admin REST API — the scope settings of a scope FOR A PARTICULAR USER
     * ({@code GET system-scopes/{base64(scopeName)}?username=…}). The path segment is base64-encoded because the
     * scope name contains a colon ({@code apim:subscribe}); the admin API decodes it (same encoding the legacy
     * {@code RestAPIAdminImpl.retrieveScopesForParticularUser} applies). This is the lookup change-owner performs
     * to decide whether a candidate owner is a valid subscriber.
     */
    public static String getSystemScopeForUserURL(String baseUrl, String scopeName, String username) {
        String encodedScope = Base64.getEncoder().encodeToString(scopeName.getBytes(StandardCharsets.UTF_8));
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "system-scopes/"
                + URLEncoder.encode(encodedScope, StandardCharsets.UTF_8) + "?username="
                + URLEncoder.encode(username, StandardCharsets.UTF_8);
    }

    /** Admin REST API — export a throttling policy by name + type ({@code sub}/{@code app}/{@code api}/{@code global}). */
    public static String getThrottlePolicyExportURL(String baseUrl, String name, String type) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "throttling/policies/export?name="
                + URLEncoder.encode(name, StandardCharsets.UTF_8) + "&type=" + type;
    }

    /** Admin REST API — import a throttling policy (multipart file); {@code overwrite} controls update vs conflict. */
    public static String getThrottlePolicyImportURL(String baseUrl, String overwrite) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "throttling/policies/import?overwrite=" + overwrite;
    }

    /** Admin REST API — deny (blocking-condition) policies collection (list/create). */
    public static String getDenyPoliciesURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "throttling/deny-policies";
    }

    /** Admin REST API — a single deny policy by condition id (get/update-status/delete). NOTE: singular path. */
    public static String getDenyPolicyByIdURL(String baseUrl, String conditionId) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "throttling/deny-policy/" + conditionId;
    }

    /** Admin REST API — API categories collection (list/create). */
    public static String getApiCategoriesURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "api-categories";
    }

    /** Admin REST API — a single API category by id (update/delete). */
    public static String getApiCategoryByIdURL(String baseUrl, String categoryId) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "api-categories/" + categoryId;
    }

    /** Admin REST API — key managers collection (list/create). */
    public static String getKeyManagersURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "key-managers";
    }

    /** Admin REST API — a single key manager by id (get/update/delete). */
    public static String getKeyManagerByIdURL(String baseUrl, String keyManagerId) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "key-managers/" + keyManagerId;
    }

    /** Governance REST API — rulesets collection (list/create). */
    public static String getGovernanceRulesetsURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_GOVERNANCE + "rulesets";
    }

    /** Governance REST API — a single ruleset by id (get/update/delete). */
    public static String getGovernanceRulesetByIdURL(String baseUrl, String rulesetId) {
        return baseUrl + Constants.DEFAULT_APIM_GOVERNANCE + "rulesets/" + rulesetId;
    }

    /** Governance REST API — the raw ruleset content by id. */
    public static String getGovernanceRulesetContentURL(String baseUrl, String rulesetId) {
        return baseUrl + Constants.DEFAULT_APIM_GOVERNANCE + "rulesets/" + rulesetId + "/content";
    }

    /** Governance REST API — policies collection (list/create). */
    public static String getGovernancePoliciesURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_GOVERNANCE + "policies";
    }

    /** Governance REST API — a single policy by id (get/update/delete). */
    public static String getGovernancePolicyByIdURL(String baseUrl, String policyId) {
        return baseUrl + Constants.DEFAULT_APIM_GOVERNANCE + "policies/" + policyId;
    }

    /** Governance REST API — artifact compliance for an API by id. */
    public static String getGovernanceApiComplianceURL(String baseUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_APIM_GOVERNANCE + "artifact-compliance/api/" + apiId;
    }

    /** Admin REST API — custom (Siddhi) throttling rules (create/list). */
    public static String getCustomThrottlingPoliciesURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "throttling/policies/custom";
    }

    /** Admin REST API — a single custom throttling rule by id (get/update/delete). */
    public static String getCustomThrottlingPolicyByIdURL(String baseUrl, String policyId) {
        return baseUrl + Constants.DEFAULT_APIM_ADMIN + "throttling/policies/custom/" + policyId;
    }

    public static String getSwaggerURL(String baseUrl, String resourceType, String resourceId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + resourceType + "/" + resourceId + "/swagger";
    }

    /** Publisher REST API — AsyncAPI definition import (multipart {@code file} + {@code additionalProperties}). */
    public static String getImportAsyncApiURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/import-asyncapi";
    }

    /** Publisher REST API — an API's AsyncAPI definition (GET to read, multipart PUT {@code file} to replace). */
    public static String getAsyncApiDefinitionURL(String baseUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/" + apiId + "/asyncapi";
    }

    /** Publisher REST API — create an API from a service catalog entry (POST, JSON body). */
    public static String getImportServiceURL(String baseUrl, String serviceKey) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/import-service?serviceKey="
                + URLEncoder.encode(serviceKey, StandardCharsets.UTF_8);
    }

    /** Publisher REST API — reimport an API's definition from its service catalog entry (PUT, no body). */
    public static String getReimportServiceURL(String baseUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/" + apiId + "/reimport-service";
    }

    /**
     * Publisher REST API — import an API project archive, optionally overwriting the existing API. The importing user
     * becomes the provider ({@code preserveProvider=false}), so one project works for any actor and tenant.
     */
    public static String getApiArchiveImportURL(String baseUrl, boolean overwrite) {
        return getApiArchiveImportURL(baseUrl) + "?overwrite=" + overwrite + "&preserveProvider=false";
    }

    /**
     * Resident key manager scope endpoint ({@code GET /api/identity/oauth2/v1.0/scopes/name/{name}}), tenant-qualified
     * with {@code /t/<domain>} for a non-super tenant. Returns the scope as REGISTERED in the key manager, i.e. the
     * role bindings the token endpoint enforces.
     */
    public static String getKeyManagerScopeURL(String baseUrl, String tenantDomain, String scopeName) {
        String tenantPrefix = Constants.SUPER_TENANT_DOMAIN.equals(tenantDomain) ? "" : "t/" + tenantDomain + "/";
        return baseUrl + tenantPrefix + "api/identity/oauth2/v1.0/scopes/name/"
                + URLEncoder.encode(scopeName, StandardCharsets.UTF_8);
    }

    /** Publisher REST API — AsyncAPI definition validation (multipart file / url). */
    public static String getValidateAsyncApiURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/validate-asyncapi";
    }

    /** Publisher REST API — OpenAPI definition validation (multipart file / url). */
    public static String getValidateOpenAPIURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/validate-openapi";
    }

    /** Publisher REST API — linter custom rules. */
    public static String getLinterCustomRulesURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "linter-custom-rules";
    }

    /** Publisher REST API — available throttling policies for a policy level (subscription / api / application). */
    public static String getPublisherThrottlingPoliciesURL(String baseUrl, String policyLevel) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "throttling-policies/" + policyLevel;
    }

    /**
     * Publisher REST API — the publisher settings document, which advertises (among other things) the tenant's
     * resolved default advanced/subscription throttling policies (SettingsMappingUtil reads them through
     * APIUtil.getDefaultAPILevelPolicy / getDefaultSubscriptionPolicy).
     */
    public static String getPublisherSettingsURL(String baseUrl) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "settings";
    }


    public static String getInternalAPIKey(String baseUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "apis/" + apiId + "/generate-key";
    }

    /** Publisher REST API — an API Product's swagger/OpenAPI definition. */
    public static String getAPIProductSwaggerURL(String baseUrl, String apiProductId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "api-products/" + apiProductId + "/swagger";
    }

    /** Publisher REST API — create a new version of an API Product (copy). */
    public static String getAPIProductNewVersionURL(String baseUrl, String newVersion, boolean defaultVersion,
                                                    String apiProductId) {
        return baseUrl + Constants.DEFAULT_APIM_API_DEPLOYER + "api-products/copy-api-products?newVersion="
                + newVersion + "&defaultVersion=" + defaultVersion + "&apiProductId=" + apiProductId;
    }

    // --- API-bound API Key endpoints (devportal) ---

    public static String getAPIBoundApiKeyGenerateURL(String baseUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "apis/" + apiId + "/api-keys/generate";
    }

    public static String getAPIBoundApiKeyRegenerateURL(String baseUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "apis/" + apiId + "/api-keys/regenerate";
    }

    public static String getAPIBoundApiKeysListURL(String baseUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "apis/" + apiId + "/api-keys";
    }

    public static String getAPIBoundApiKeyRevokeURL(String baseUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "apis/" + apiId + "/api-keys/revoke";
    }

    public static String getAPIBoundApiKeyAssociateURL(String baseUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "apis/" + apiId + "/api-keys/associate";
    }

    public static String getAPIBoundApiKeyDissociateURL(String baseUrl, String apiId) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "apis/" + apiId + "/api-keys/dissociate";
    }

    public static String getAppApiKeyAssociateURL(String baseUrl, String appId, String keyType) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "applications/" + appId + "/api-keys/" + keyType + "/associate";
    }

    public static String getAppApiKeyDissociateURL(String baseUrl, String appId, String keyType) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "applications/" + appId + "/api-keys/" + keyType + "/dissociate";
    }

    public static String getAppApiKeyAssociationsURL(String baseUrl, String appId, String keyType) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "applications/" + appId + "/api-keys/" + keyType + "/associations";
    }

    // --- Legacy (application-level) API Key endpoints ---

    public static String getLegacyApiKeysListURL(String baseUrl, String applicationId, String keyType) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "applications/" + applicationId + "/api-keys/" + keyType;
    }

    public static String getLegacyApiKeyRegenerateURL(String baseUrl, String applicationId, String keyType) {
        return baseUrl + Constants.DEFAULT_DEVPORTAL + "applications/" + applicationId + "/api-keys/" + keyType + "/regenerate";
    }

    /**
     * Extracts a value from a JSON payload using a JSONPath expression.
     * Sample JSONPath expressions:
     *  - JSON Object: "id" or "$.id" or "$.operations[0].verb"
     *  - JSON Array: "[0].id" or "$[0].id"
     *
     * @param jsonPayload the JSON string to parse
     * @param path        the JSONPath
     * @return the extracted value as an Object
     * @throws IOException if the payload is invalid or the path is not found
     */
    public static Object extractValueFromPayload(String jsonPayload, String path) throws IOException {

        if (StringUtils.isBlank(jsonPayload)) {
            throw new IOException("JSON payload is null or empty.");
        }

        String trimmedPath = path.trim();
        String jsonPath = normalizeJsonPath(trimmedPath);

        try {
            return JsonPath.read(jsonPayload, jsonPath);
        } catch (Exception e) {
            throw new IOException("Path '" + jsonPath + "' not found or invalid in JSON payload.", e);
        }
    }

    /**
     * Finds an entry by {@code name} in a paginated list payload ({@code {"list":[{"id","name",...}]}}) and
     * returns its {@code id}, or {@code null} if no entry matches. Used to reference a named resource (e.g. a
     * built-in governance ruleset) whose id is not known ahead of time.
     */
    public static String extractIdByName(String jsonPayload, String name) throws IOException {

        if (StringUtils.isBlank(jsonPayload)) {
            throw new IOException("JSON payload is null or empty.");
        }
        try {
            java.util.List<Object> ids = JsonPath.read(jsonPayload,
                    "$.list[?(@.name == '" + name + "')].id");
            return ids.isEmpty() ? null : String.valueOf(ids.get(0));
        } catch (Exception e) {
            throw new IOException("Failed to locate id for name '" + name + "' in list payload.", e);
        }
    }

    /**
     * Parses a response body as JSON after asserting the call SUCCEEDED with a body (§7). Without the guard a
     * failed or empty response throws an opaque {@code JSONException}/NPE that names neither the status nor the
     * body, so the real failure is invisible in CI.
     *
     * @param response the response to parse
     * @param what     what was being read, for the failure message (include the id where there is one)
     */
    public static JSONObject requireJsonBody(HttpResponse response, String what) {
        Assert.assertTrue(response != null && response.getResponseCode() >= 200 && response.getResponseCode() < 300
                        && response.getData() != null && !response.getData().isBlank(),
                what + " — expected a 2xx response with a JSON body, got: "
                        + (response == null ? "null" : response.getResponseCode() + " / " + response.getData()));
        return new JSONObject(response.getData());
    }

    /**
     * Normalizes shorthand paths into valid JSONPath expressions based on payload structure.
     * - If starts with "$", returns as-is (e.g., "$" -> "$").
     * - If starts with "[", prepends "$" (e.g., "[0].key" -> "$[0].key").
     * - Otherwise, prepends "$." (e.g., "list[0]" -> "$.list[0]").
     *
     * @param path        The shorthand path provided in the Gherkin step.
     * @return A valid, absolute JSONPath starting with "$".
     */
    private static String normalizeJsonPath(String path) {
        String trimmedPath = path.trim();

        // If path already starts with "$", return as-is
        if (trimmedPath.startsWith(Constants.JSON_PATH_ROOT)) {
            return trimmedPath;
        }

        // JSON Arrays: If it starts with "[", prepend "$"
        if (trimmedPath.startsWith(Constants.JSON_ARRAY_START_TOKEN)) {
            return Constants.JSON_PATH_ROOT + trimmedPath;
        }

        // JSON Objects: Otherwise, prepend "$."
        return Constants.JSON_PATH_ROOT_WITH_DOT + trimmedPath;
    }

    /**
     * Resolves the value from context only if the input is a context key (e.g., "<sampleKey>").
     * If the input is not wrapped in brackets, it returns the input string as-is.
     *
     * @param input the string to check and potentially resolve
     * @return the resolved context value or the original input string
     */
    public static Object resolveIfContextKey(String input) {
        if (input != null && input.startsWith("<") && input.endsWith(">")) {
            return TestContext.resolve(input);
        }
        return input;
    }

    /**
     * Normalizes a context key by removing surrounding angle brackets (< >), if present.
     *
     * @param key the raw key string from the step definition
     * @return the cleaned key without angle brackets
     */
    public static String normalizeContextKey(String key) {
        if (key != null && key.startsWith("<") && key.endsWith(">")) {
            return key.substring(1, key.length() - 1);
        }
        return key;
    }

    /**
     * Replaces name placeholders of the form {@code ${UNIQUE:<base>}} in a JSON payload with a
     * runner-unique value generated by {@link Names#unique(String)}. This lets payload files keep
     * stable base names while every runner instance gets distinct resource names/contexts.
     *
     * @param payload the raw payload string, potentially containing placeholders
     * @return the payload with placeholders substituted
     */
    public static String resolvePayloadPlaceholders(String payload) {

        if (payload == null || !payload.contains("${UNIQUE:")) {
            return payload;
        }
        Matcher matcher = UNIQUE_PLACEHOLDER.matcher(payload);
        StringBuffer result = new StringBuffer();
        while (matcher.find()) {
            matcher.appendReplacement(result, Names.unique(matcher.group(1)));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    /**
     * Merges two TOML files. Values from the changesTomlPath will override those in the baseTomlPath.
     *
     * @param baseTomlPath    path to the base TOML file
     * @param changesTomlPath path to the TOML file with changes
     * @return merged TOML content as a String
     * @throws IOException if reading files fails
     */
    public static String mergeToml(String baseTomlPath, String changesTomlPath) throws IOException {
        TomlMapper tomlMapper = new TomlMapper();

        // Read TOMLs into JsonNode trees
        ObjectNode baseNode = (ObjectNode) tomlMapper.readTree(new File(baseTomlPath));
        ObjectNode changesNode = (ObjectNode) tomlMapper.readTree(new File(changesTomlPath));

        deepMerge(baseNode, changesNode);
        return tomlMapper.writerWithDefaultPrettyPrinter().writeValueAsString(baseNode);
    }

    /**
     * Merges a sequence of TOML change-overlays onto a base TOML, applying each in order (later overlays
     * override earlier ones). Lets a block layer a small feature-specific overlay on top of the shared
     * {@code basic} overlay without copying the whole distribution config into a full-file replacement.
     *
     * @param baseTomlPath     path to the base TOML (the product distribution config)
     * @param changesTomlPaths ordered paths to change-overlays, each deep-merged onto the accumulated result
     * @return the merged TOML as a string
     */
    public static String mergeTomls(String baseTomlPath, List<String> changesTomlPaths) throws IOException {
        TomlMapper tomlMapper = new TomlMapper();
        ObjectNode baseNode = (ObjectNode) tomlMapper.readTree(new File(baseTomlPath));
        for (String changesTomlPath : changesTomlPaths) {
            ObjectNode changesNode = (ObjectNode) tomlMapper.readTree(new File(changesTomlPath));
            deepMerge(baseNode, changesNode);
        }
        return tomlMapper.writerWithDefaultPrettyPrinter().writeValueAsString(baseNode);
    }

    /**
     * Produces the default-lane {@code deployment.toml} exactly the way the parallel block lane does: the shared
     * {@code basic} overlay merged onto the product distribution config. Anything that constructs a
     * {@code DynamicApimContainer} directly (e.g. framework-verification tests) MUST use this rather than read
     * {@code basic/deployment.toml} verbatim — {@code basic} is an overlay, not a complete server config, so
     * passing it as-is boots an under-configured server that exits during startup.
     *
     * @param moduleDir the integration-v2 cucumber-tests module directory
     * @return the merged (distribution + basic) deployment.toml content
     */
    public static String resolveDefaultToml(String moduleDir) throws IOException {
        String basePath = java.nio.file.Paths.get(moduleDir, Constants.DISTRIBUTION_TOML_PATH).normalize().toString();
        String overlayPath = java.nio.file.Paths.get(moduleDir, Constants.DEFAULT_TOML_PATH).normalize().toString();
        return mergeToml(basePath, overlayPath);
    }

    /**
     * Applies template overlays to a product configuration template, in order: the template counterpart of
     * {@link #mergeTomls}. Each overlay sets leaf values at element paths; see {@link J2TemplateOverlay} for the
     * format and its exactly-one-match rule.
     *
     * @param baseTemplatePath path to the product template
     * @param overlayPaths     ordered paths to template overlays
     * @return the template with every overlay applied
     */
    public static String mergeJ2(String baseTemplatePath, List<String> overlayPaths) throws IOException {
        String merged = Files.readString(java.nio.file.Paths.get(baseTemplatePath));
        for (String overlayPath : overlayPaths) {
            try {
                merged = J2TemplateOverlay.merge(merged, Files.readString(java.nio.file.Paths.get(overlayPath)));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(overlayPath + " cannot be applied to " + baseTemplatePath + ": "
                        + e.getMessage(), e);
            }
        }
        return merged;
    }

    /**
     * Produces the default-lane template overlays, the template counterpart of {@link #resolveDefaultToml}: every
     * {@code .j2} file under {@code basic/templates} merged onto the product distribution template at the same
     * relative path. Anything that constructs a {@code DynamicApimContainer} applies these through
     * {@link #applyDefaultTemplates} so it boots the same configuration as the parallel block lane.
     *
     * @param moduleDir the integration-v2 cucumber-tests module directory
     * @return merged template content keyed by its path relative to {@code repository/resources/conf/templates}
     */
    public static Map<String, String> resolveDefaultTemplates(String moduleDir) throws IOException {
        java.nio.file.Path overlays = java.nio.file.Paths.get(moduleDir, Constants.DEFAULT_TEMPLATE_OVERLAYS_PATH)
                .normalize();
        java.nio.file.Path templates = java.nio.file.Paths.get(moduleDir, Constants.DISTRIBUTION_TEMPLATES_PATH)
                .normalize();
        if (!Files.isDirectory(overlays)) {
            throw new IllegalStateException("Template overlay directory not found: " + overlays);
        }
        Map<String, String> merged = new TreeMap<>();
        List<java.nio.file.Path> overlayFiles;
        try (Stream<java.nio.file.Path> files = Files.walk(overlays)) {
            overlayFiles = files.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".j2"))
                    .sorted()
                    .collect(Collectors.toList());
        }
        for (java.nio.file.Path overlay : overlayFiles) {
            String relativePath = overlays.relativize(overlay).toString().replace(File.separatorChar, '/');
            java.nio.file.Path template = templates.resolve(relativePath);
            if (!Files.isRegularFile(template)) {
                throw new IllegalStateException("Template overlay " + overlay + " has no product template at "
                        + template);
            }
            merged.put(relativePath, mergeJ2(template.toString(), List.of(overlay.toString())));
        }
        return merged;
    }

    /**
     * Applies the default-lane template overlays ({@link #resolveDefaultTemplates}) to an all-in-one container.
     * Must be called before the container starts.
     *
     * @param container the container to configure
     * @param moduleDir the integration-v2 cucumber-tests module directory
     * @return the applied template paths, relative to {@code repository/resources/conf/templates}
     */
    public static List<String> applyDefaultTemplates(DynamicApimContainer container, String moduleDir)
            throws IOException {
        Map<String, String> templates = resolveDefaultTemplates(moduleDir);
        for (Map.Entry<String, String> template : templates.entrySet()) {
            container.withTemplate(template.getKey(), template.getValue());
        }
        return new ArrayList<>(templates.keySet());
    }

    /**
     * Recursively merges two ObjectNode instances. Values from changesNode override those in baseNode or
     * add if not present.
     *
     * @param baseNode    the base ObjectNode to be modified
     * @param changesNode the ObjectNode with changes to apply
     */
    private static void deepMerge(ObjectNode baseNode, ObjectNode changesNode) {

        changesNode.fieldNames().forEachRemaining(field -> {
            JsonNode changeVal = changesNode.get(field);
            JsonNode baseVal = baseNode.get(field);

            // If both values are objects, merge recursively
            if (baseVal != null && baseVal.isObject() && changeVal.isObject()) {
                deepMerge((ObjectNode) baseVal, (ObjectNode) changeVal);
            } else {
                baseNode.set(field, changeVal);
            }
        });
    }

    /**
     * Evaluates the given XPath on the SOAP/XML string and returns the text of all
     * matched elements.
     *
     * @param soapXml        XML content
     * @param axiomXPathExpr XPath expression selecting elements
     * @return list of text values from matched elements
     * @throws JaxenException if the XPath is invalid or evaluation fails
     */
    public static List<String> getNodeTextsByXPath(String soapXml, String axiomXPathExpr) throws JaxenException {
        OMXMLParserWrapper builder = OMXMLBuilderFactory.createOMBuilder(new StringReader(soapXml));
        OMElement root = builder.getDocumentElement();
        try {
            AXIOMXPath xp = new AXIOMXPath(axiomXPathExpr);
            @SuppressWarnings("unchecked")
            List<Object> nodes = xp.selectNodes(root);
            List<String> out = new ArrayList<>(nodes.size());
            for (Object n : nodes) out.add(((OMElement) n).getText());
            return out;
        } finally {
            builder.close();
        }
    }

    /**
     * Retrieves a Tenant object from the TestContext using the specified key.
     * If the key is not found or the value is not a Tenant, the method fails the test.
     *
     * @param contextKey the key to look up in the TestContext
     * @return the Tenant object associated with the key
     */
    public static Tenant getTenantFromContext(String contextKey) {
        Object value = TestContext.get(contextKey);
        if (value == null) {
            Assert.fail("Tenant not found in context: " + contextKey);
        }
        if (!(value instanceof Tenant)) {
            Assert.fail("Context value for '" + contextKey + "' is not a Tenant: " + value.getClass().getName());
        }
        return (Tenant) value;
    }

    /**
     * Parses a string as a JSON value.
     *
     * @param value the JSON value as a string
     * @return the parsed value as a JSONObject, JSONArray, String,
     * Number, Boolean, or JSONObject.NULL
     * @throws IllegalArgumentException if the input is null, blank, or invalid JSON
     */
    public static Object parseConfigValue(String value) {

        value = value.trim();
        try {
            return new JSONTokener(value.trim()).nextValue();
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid JSON value to append: " + value, e);
        }
    }

    /**
     * Reads a JSON file from the classpath and returns the value for the given key.
     *
     * @param filePath path to the JSON file in the classpath
     * @param key      key to look up in the JSON content
     * @return value associated with the key
     * @throws Exception if the file is missing, unreadable, or the key is not found
     */
    public static Object getValueFromFileByKey(String filePath, String key) throws Exception {
        InputStream inputStream = Utils.class.getClassLoader().getResourceAsStream(filePath);
        if (inputStream == null) {
            throw new FileNotFoundException("File not found on classpath: " + filePath);
        }

        String content = IOUtils.toString(inputStream, StandardCharsets.UTF_8);
        ObjectMapper objectMapper = new ObjectMapper();

        Map<String, Object> valuesMap = objectMapper.readValue(content, new TypeReference<>() {});

        if (!valuesMap.containsKey(key)) {
            throw new IllegalStateException(
                    "No value found for key: " + key + ". Available keys: " + valuesMap.keySet()
            );
        }

        return valuesMap.get(key);
    }

    /**
     * Builds the default lookup key using database type, tenant domain, and username.
     *
     * @return composite key in the format dbType|tenantDomain|username
     */
    public static String buildUserScopedKey(Tenant tenant, User currentuser) {
        String dbType = System.getenv(Constants.API_MANAGER_DATABASE_TYPE);
        if (dbType == null) {
            throw new IllegalStateException("DB type is not set in environment variables");
        }

        String tenantDomain = tenant.getDomain();
        String username = currentuser.getUserNameWithoutDomain();

        if (tenantDomain == null || username == null) {
            throw new IllegalStateException("Tenant domain or username not found in TestContext. " +
                            "tenantDomain=" + tenantDomain + ", username=" + username);
        }
        // Create the composite key in the format dbType|tenantDomain|username
        return String.join(Constants.COMPOSITE_KEY_DELIMITER, dbType, tenantDomain, username);
    }

    /**
     * Replaces context placeholders (for example, {{subscriptionId}}) in the given input
     * string with the corresponding values stored in {@link TestContext}.
     *
     * @param input the input string
     * @return the input string with all placeholders resolved using values from {@link TestContext}
     */
    public static String resolveContextPlaceholders(String input) {
        return resolveContextPlaceholders(input, java.util.function.UnaryOperator.identity());
    }

    /** Resolves context placeholders in XML, escaping each substituted value. */
    public static String resolveXmlContextPlaceholders(String input) {
        return resolveContextPlaceholders(input, Utils::escapeXml);
    }

    private static String resolveContextPlaceholders(String input,
                                                    java.util.function.UnaryOperator<String> transform) {
        if (input == null) {
            return null;
        }

        Matcher matcher = Constants.CONTEXT_PLACEHOLDER_PATTERN.matcher(input);
        StringBuilder resolved = new StringBuilder();

        while (matcher.find()) {
            String contextKey = matcher.group(1).trim();
            Object value = TestContext.get(contextKey);

            if (value == null) {
                throw new IllegalStateException("No value found in TestContext for key: " + contextKey);
            }

            matcher.appendReplacement(resolved, Matcher.quoteReplacement(transform.apply(String.valueOf(value))));
        }

        matcher.appendTail(resolved);
        return resolved.toString();
    }

    /**
     * Escapes the XML metacharacters ({@code & < > " '}) in a value that is interpolated into a hand-built
     * SOAP/XML envelope, so a value containing one of them (e.g. a password or role name with {@code &})
     * cannot corrupt the envelope. {@code &} is replaced first so the other entities are not double-escaped.
     * Safe for both element text and attribute values. A {@code null} value maps to an empty string.
     */
    public static String escapeXml(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }

    /**
     * Decodes the five predefined XML entities in text read out of an XML/SOAP response, the inverse of
     * {@link #escapeXml}. {@code &amp;} is decoded last so an escaped entity ({@code &amp;lt;}) decodes to its
     * literal text ({@code &lt;}) rather than to the character. A {@code null} value is returned unchanged.
     */
    public static String unescapeXml(String value) {
        if (value == null) {
            return null;
        }
        return value.replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&amp;", "&");
    }

    /**
     * Returns the first JSON object in the given array that matches all provided key-value pairs.
     *
     * @param list     the JSON array containing objects to search
     * @param criteria map of field names and expected values to match
     * @return the matching JSON object
     * @throws AssertionError if no matching object is found
     */
    public static JSONObject findMatchingJsonObjectInArray(JSONArray list, Map<String, String> criteria) {

        for (int i = 0; i < list.length(); i++) {
            JSONObject item = list.getJSONObject(i);
            boolean matches = true;

            for (Map.Entry<String, String> entry : criteria.entrySet()) {
                String actualValue = item.optString(entry.getKey(), "");
                String expectedValue = entry.getValue();

                if (!actualValue.equalsIgnoreCase(expectedValue)) {
                    matches = false;
                    break;
                }
            }

            if (matches) {
                return item;
            }
        }
        throw new AssertionError("No matching resource found for criteria: " + criteria);
    }

    /**
     * Asserts that the actual configuration value matches the expected value.
     * Supports booleans, numbers, JSON arrays, JSON objects, and strings.
     *
     * @param actualValue   the actual value to compare
     * @param expectedValue the expected value as a string
     * @throws AssertionError if values do not match
     */
    public static void assertConfigValueMatchesExpectedValue(Object actualValue, String expectedValue) {

        if (StringUtils.isBlank(expectedValue)) {
            Assert.assertNull(actualValue, "Expected null/empty but got: " + actualValue);
            return;
        }

        if (actualValue == null) {
            Assert.fail("Expected value '" + expectedValue + "' but got null");
        }

        try {
            switch (actualValue) {
                case Boolean b -> {
                    Assert.assertEquals(String.valueOf(actualValue), expectedValue, "Boolean values do not match");
                    return;
                }
                case Number number -> {
                    Assert.assertEquals(String.valueOf(actualValue), expectedValue, "Numeric values do not match");
                    return;
                }
                case JSONArray actualArray -> {
                    JSONArray expectedArray = new JSONArray(expectedValue);
                    JSONAssert.assertEquals(expectedArray, actualArray, JSONCompareMode.LENIENT);
                    return;
                }
                case JSONObject actualObject -> {
                    JSONObject expectedObject = new JSONObject(expectedValue);
                    JSONAssert.assertEquals(expectedObject, actualObject, JSONCompareMode.LENIENT);
                    return;
                }
                default -> {
                }
            }

            Assert.assertEquals(String.valueOf(actualValue), expectedValue, "String values do not match");
        } catch (Exception e) {
            log.error("Error comparing values. Actual: " + actualValue + ", Expected: " + expectedValue, e);
            throw new AssertionError("Comparison failed: " + e.getMessage(), e);
        }
    }

    /**
     * True if the zip has at least one entry whose base file name equals any of {@code fileNames} — a light
     * membership check (no extraction) used to verify a downloaded export archive is COMPLETE before relying on
     * it. A corrupt/truncated/unreadable archive reads as "missing" (returns false), so callers can re-export.
     */
    public static boolean zipContainsEntryNamed(File zipFile, String... fileNames) {
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zipFile)))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName();
                int slash = name.lastIndexOf('/');
                String base = slash < 0 ? name : name.substring(slash + 1);
                for (String fn : fileNames) {
                    if (base.equals(fn)) {
                        return true;
                    }
                }
                zis.closeEntry();
            }
        } catch (IOException corruptOrUnreadable) {
            return false;
        }
        return false;
    }

    /**
     * The UTF-8 CONTENT of the first zip entry whose base file name equals any of {@code fileNames}, or null when
     * no entry matches or the archive is unreadable. The counterpart of {@link #zipContainsEntryNamed} for the
     * case where presence is not enough: that check returns true for a ZERO-BYTE entry, so an export that wrote
     * the right file names with no content reads as complete. Callers assert the returned text is non-blank.
     */
    public static String zipEntryText(File zipFile, String... fileNames) {
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zipFile)))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName();
                int slash = name.lastIndexOf('/');
                String base = slash < 0 ? name : name.substring(slash + 1);
                for (String fn : fileNames) {
                    if (base.equals(fn)) {
                        return new String(zis.readAllBytes(), StandardCharsets.UTF_8);
                    }
                }
                zis.closeEntry();
            }
        } catch (IOException corruptOrUnreadable) {
            return null;
        }
        return null;
    }

    /**
     * Copies {@code zipFile} into a NEW delete-on-exit zip in which the first entry whose base file name is
     * {@code fileName} has its UTF-8 content replaced by {@code edit.apply(oldContent)}; every other entry, and the
     * directory layout, is copied byte for byte. Used to change a field of an exported archive's definition
     * ({@code api_product.json}) before importing it again, without re-creating the archive's structure by hand.
     * Fails when no entry has that name, so a mistyped name cannot import the archive unchanged.
     */
    public static File rewriteZipEntry(File zipFile, String fileName, java.util.function.UnaryOperator<String> edit)
            throws IOException {
        File edited = File.createTempFile("edited-archive", ".zip");
        edited.deleteOnExit();
        boolean rewritten = false;
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zipFile)));
             ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(edited)))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName();
                byte[] content = zis.readAllBytes();
                String base = name.substring(name.lastIndexOf('/') + 1);
                if (!rewritten && !entry.isDirectory() && base.equals(fileName)) {
                    content = edit.apply(new String(content, StandardCharsets.UTF_8))
                            .getBytes(StandardCharsets.UTF_8);
                    rewritten = true;
                }
                zos.putNextEntry(new ZipEntry(name));
                zos.write(content);
                zos.closeEntry();
                zis.closeEntry();
            }
        }
        Assert.assertTrue(rewritten, "Archive " + zipFile + " has no entry named " + fileName + " to edit");
        return edited;
    }

    /**
     * Extracts a zip archive into {@code destDir} (creating parent directories). Used by the export-archive
     * content-assertion steps (operation policy / API export) to read files out of a downloaded zip. Guards
     * against zip-slip by rejecting entries that would escape {@code destDir}.
     */
    public static void unzip(File zipFile, File destDir) throws IOException {
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zipFile)))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                File outFile = new File(destDir, entry.getName());
                if (!outFile.getCanonicalPath().startsWith(destDir.getCanonicalPath() + File.separator)) {
                    throw new IOException("Zip entry escapes target directory: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    outFile.mkdirs();
                } else {
                    File parent = outFile.getParentFile();
                    if (parent != null) {
                        parent.mkdirs();
                    }
                    try (OutputStream os = new BufferedOutputStream(new FileOutputStream(outFile))) {
                        byte[] buffer = new byte[4096];
                        int len;
                        while ((len = zis.read(buffer)) != -1) {
                            os.write(buffer, 0, len);
                        }
                    }
                }
                zis.closeEntry();
            }
        }
    }

    /**
     * Zips the contents of {@code sourceDir} into {@code zipFile} — each file placed under a top-level directory
     * named after {@code sourceDir} (so an extracted archive keeps the {@code <policyName_version>/...} layout the
     * operation-policy import expects). Used by the malformed-archive import negative.
     */
    public static void zipDirectory(File sourceDir, File zipFile) throws IOException {
        String rootName = sourceDir.getName();
        try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(zipFile)))) {
            File[] children = sourceDir.listFiles();
            if (children != null) {
                for (File child : children) {
                    zos.putNextEntry(new ZipEntry(rootName + "/" + child.getName()));
                    zos.write(Files.readAllBytes(child.toPath()));
                    zos.closeEntry();
                }
            }
        }
    }

    /**
     * A trust-all {@link javax.net.ssl.SSLContext} for talking to the suite's self-signed containers.
     *
     * <p>{@link javax.net.ssl.X509ExtendedTrustManager}, NOT {@code X509TrustManager}: the JDK performs HOSTNAME
     * verification inside the extended check, so a plain trust-all manager still rejects a host the certificate
     * does not name (e.g. an IP, as when {@code TESTCONTAINERS_HOST_OVERRIDE} hands out the VM address).
     * Supplying {@code SSLParameters} with a null endpoint-identification algorithm does NOT work --
     * {@code HttpClient} overrides it.
     *
     * <p>TEST-ONLY, and the reason it is centralised: three step classes had hand-rolled copies of this, so a
     * correction to the hostname-verification subtlety above had to be made in three places or not at all.
     */
    public static javax.net.ssl.SSLContext trustAllSslContext() throws java.security.NoSuchAlgorithmException,
            java.security.KeyManagementException {

        javax.net.ssl.SSLContext sslContext = javax.net.ssl.SSLContext.getInstance("TLS");
        sslContext.init(null, new javax.net.ssl.TrustManager[]{new javax.net.ssl.X509ExtendedTrustManager() {
            public void checkClientTrusted(java.security.cert.X509Certificate[] chain, String authType) { }

            public void checkServerTrusted(java.security.cert.X509Certificate[] chain, String authType) { }

            public void checkClientTrusted(java.security.cert.X509Certificate[] chain, String authType,
                                           java.net.Socket socket) { }

            public void checkServerTrusted(java.security.cert.X509Certificate[] chain, String authType,
                                           java.net.Socket socket) { }

            public void checkClientTrusted(java.security.cert.X509Certificate[] chain, String authType,
                                           javax.net.ssl.SSLEngine engine) { }

            public void checkServerTrusted(java.security.cert.X509Certificate[] chain, String authType,
                                           javax.net.ssl.SSLEngine engine) { }

            public java.security.cert.X509Certificate[] getAcceptedIssuers() {
                return new java.security.cert.X509Certificate[0];
            }
        }}, new java.security.SecureRandom());
        return sslContext;
    }


    /**
     * The {@code count} of a paginated/list response, or -1 when it is not a 200 with a body.
     *
     * <p>-1 rather than 0 or an exception on purpose: a poll comparing against an expected count must be able to
     * tell "not a readable listing yet" from "a readable listing that genuinely reports zero".
     */
    public static int listCountOf(HttpResponse response) {

        if (response == null || response.getResponseCode() != 200
                || response.getData() == null || response.getData().isBlank()) {
            return -1;
        }
        try {
            return new JSONObject(response.getData()).optInt("count", -1);
        } catch (JSONException malformedDuringWarmup) {
            // Callers use this inside a retryUntil predicate, which retries only IOException -- an unchecked
            // JSONException would escape and kill the poll on the first malformed 200. -1 = not readable yet.
            return -1;
        }
    }

}
