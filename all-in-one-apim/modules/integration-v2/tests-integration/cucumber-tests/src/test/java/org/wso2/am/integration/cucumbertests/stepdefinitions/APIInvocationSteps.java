/*
 *  Copyright (c) 2026, WSO2 LLC. (http://www.wso2.org) All Rights Reserved.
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

package org.wso2.am.integration.cucumbertests.stepdefinitions;

import io.cucumber.core.options.CurlOption;
import io.cucumber.datatable.DataTable;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.apache.http.Header;
import org.apache.http.message.BasicHeader;
import org.json.JSONArray;
import org.json.JSONObject;
import org.testng.Assert;
import org.wso2.am.integration.cucumbertests.utils.HealGate;
import org.wso2.am.integration.cucumbertests.utils.Identity;
import org.wso2.am.integration.cucumbertests.utils.Requests;
import org.wso2.am.integration.cucumbertests.utils.TestContext;
import org.wso2.am.integration.cucumbertests.utils.TenantUserProvisioner;
import org.wso2.am.integration.cucumbertests.utils.Utils;
import org.wso2.am.integration.cucumbertests.utils.clients.SimpleHTTPClient;
import org.wso2.am.integration.test.utils.Constants;
import org.wso2.carbon.automation.engine.context.beans.User;
import org.wso2.carbon.automation.test.utils.http.client.HttpResponse;

import java.io.IOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * Gateway runtime-invocation steps. Invokes deployed APIs through the block's gateway (REST/SOAP/SSE, by access
 * token or API key, with optional retry-until-status for eventual consistency), plus the OpenID userinfo
 * endpoint. The tenant context segment of the invocation URL is derived from the scenario's acting actor
 * ({@link Identity#actingActor()}) rather than the retired {@code currentTenant} pointer.
 */
public class APIInvocationSteps {

    private static final Log log = LogFactory.getLog(APIInvocationSteps.class);
    private final PublisherBaseSteps publisherBaseSteps = new PublisherBaseSteps();

    /** Context key under which every invocation publishes its response for the following assertion step. */
    private static final String HTTP_RESPONSE_KEY = "httpResponse";
    /** Container port of the node {@code sse-emitter} backend (published to the host — see {@code NodeAppServer}). */
    private static final int SSE_EMITTER_PORT = 3021;
    /** The SSE media type — what an SSE client asks for and what the emitter streams back. */
    private static final String SSE_CONTENT_TYPE = "text/event-stream";
    /**
     * Sub-path appended to an SSE API's gateway context. The API's single operation is {@code /*}, and synapse
     * renders that as {@code url-mapping="/*"} — which needs a non-empty sub-path to match, so the bare context
     * would 404. The emitter serves the stream on every non-reserved path, so the segment itself is arbitrary
     * (legacy used its servlet's {@code /memory} mapping).
     */
    private static final String SSE_TOPIC_PATH = "/events";
    /** Context key holding the number of SSE events the last SSE invocation received through the gateway. */
    private static final String SSE_EVENTS_RECEIVED_KEY = "sseEventsReceived";

    /**
     * Inter-frame cadence the emitter is asked for on a QUOTA arc ({@code delayMs}). One second per event, so a
     * handful of events already spans several seconds — long enough for the gateway's event-quota decision to take
     * effect mid-stream. The emitter's own default (50ms) would finish the whole stream inside the decision's
     * propagation window, which would read as "not throttled" for a timing reason rather than a product one.
     */
    private static final int THROTTLED_SSE_DELAY_MILLIS = 1000;
    /**
     * Read-stall bound for a gateway invocation made inside a {@link Utils#retryUntil} attempt. A request the
     * gateway accepts but never answers then fails as a retriable {@link java.net.SocketTimeoutException} and the
     * next attempt is sent, instead of the attempt holding until the gateway's own 180-second socket timeout closes
     * the window. Twice the longest deliberate backend delay in the suite (a 30-second endpoint timeout); it bounds
     * the gap between reads, so a progressing stream is unaffected.
     */
    private static final int RETRY_ATTEMPT_SOCKET_TIMEOUT_MILLIS = 60_000;
    /** Slack past a throttle window's expiry: covers the one-second, truncating resolution of the Date header. */
    private static final long THROTTLE_WINDOW_ROLLOVER_MARGIN_MILLIS = 2000L;
    private static final DateTimeFormatter THROTTLE_EXPIRY_FORMAT =
            DateTimeFormatter.ofPattern("uuuu-MMM-dd HH:mm:ssxx 'UTC'", Locale.ENGLISH);

    /**
     * The single low-level invocation primitive every step funnels through. It CLEARS any prior
     * {@code httpResponse} first, so that if the call throws (a transient connectivity error during gateway
     * warm-up, or a bad key/token) the context is left WITHOUT a stale response — a later
     * "response status code should be N" assertion then cannot be satisfied by a leftover value from an
     * earlier step. On a real response it publishes it as {@code httpResponse} and also returns it, so
     * retry loops can hold the last real response locally without re-reading shared context.
     */
    private HttpResponse execute(CurlOption.HttpMethod method, String endpointUrl, Map<String, String> headers,
                                 String payload, String contentType, boolean rawGet) throws IOException {

        return execute(method, endpointUrl, headers, payload, contentType, rawGet, 0);
    }

    /** Same invocation funnel, with a request-local read timeout for a timeout that is itself under test. */
    private HttpResponse execute(CurlOption.HttpMethod method, String endpointUrl, Map<String, String> headers,
                                 String payload, String contentType, boolean rawGet, int socketTimeoutMillis)
            throws IOException {

        return Requests.execute(() -> {
            SimpleHTTPClient client = SimpleHTTPClient.getInstance();
            if (Utils.inRetryAttempt()) {
                return client.withSocketTimeout(RETRY_ATTEMPT_SOCKET_TIMEOUT_MILLIS, () -> dispatch(client, method,
                        endpointUrl, headers, payload, contentType, rawGet, socketTimeoutMillis));
            }
            return dispatch(client, method, endpointUrl, headers, payload, contentType, rawGet, socketTimeoutMillis);
        });
    }

    private static HttpResponse dispatch(SimpleHTTPClient client, CurlOption.HttpMethod method, String endpointUrl,
                                         Map<String, String> headers, String payload, String contentType,
                                         boolean rawGet, int socketTimeoutMillis) throws IOException {
        if (rawGet) {
            // GET with the client's URI normalization DISABLED, so a percent-encoded path segment reaches the
            // gateway verbatim; method/payload/contentType are unused on this path.
            return client.doGetRaw(endpointUrl, headers);
        }
        if (socketTimeoutMillis > 0) {
            if (method != CurlOption.HttpMethod.GET) {
                throw new IllegalArgumentException("Per-request socket timeout currently supports GET only");
            }
            return client.doGetWithSocketTimeout(endpointUrl, headers, socketTimeoutMillis);
        }
        switch (method) {
            case GET:
                return client.doGet(endpointUrl, headers);
            case DELETE:
                return client.doDelete(endpointUrl, headers);
            case POST:
                return client.doPost(endpointUrl, headers, payload, contentType);
            case PUT:
                return client.doPut(endpointUrl, headers, payload, contentType);
            case PATCH:
                return client.doPatch(endpointUrl, headers, payload, contentType);
            case HEAD:
                return client.doHead(endpointUrl, headers);
            case OPTIONS:
                return client.doOptions(endpointUrl, headers);
            default:
                throw new IllegalArgumentException("Unsupported HTTP method for invocation: " + method);
        }
    }

    /**
     * Invokes a deployed API with no authentication and requires the caller's read timeout to expire. Only the
     * expected SocketTimeoutException is accepted; a successful response, gateway error response, connection
     * failure, or NullPointerException fails the scenario.
     */
    @When("I invoke the API at gateway context {string} without authentication and expect a socket timeout within {int} milliseconds")
    public void invokeApiAndExpectSocketTimeout(String context, int socketTimeoutMillis) throws IOException {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        String endpointUrl = Utils.getBaseGatewayUrl() + (resolvedContext.startsWith("/") ? "" : "/")
                + resolvedContext;
        try {
            HttpResponse response = execute(CurlOption.HttpMethod.GET, endpointUrl, new HashMap<>(), "", null, false,
                    socketTimeoutMillis);
            Assert.fail("Expected a socket read timeout after " + socketTimeoutMillis + "ms for " + endpointUrl
                    + ", but the gateway returned HTTP " + response.getResponseCode() + " with body: "
                    + response.getData());
        } catch (SocketTimeoutException expectedTimeout) {
            log.info("Expected client socket timeout while the API response was still pending: " + endpointUrl);
        }
    }

    /** Waits for the delayed upstream to finish after the gateway caller has already timed out. */
    @Then("the delayed backend should complete request {string} within {int} seconds")
    public void delayedBackendShouldComplete(String requestIdRef, int timeoutSeconds)
            throws IOException, InterruptedException {

        String requestId = Utils.resolveContextPlaceholders(TestContext.resolve(requestIdRef).toString());
        String statusUrl = Utils.getNodeBackendUrl(3001)
                + "/jaxrs_basic/services/customers/customerservice/timeout-probe/"
                + Utils.urlEncode(requestId) + "/status";
        Boolean completed = Utils.retryUntilWithInterval(timeoutSeconds * 1000L, 250L, () -> {
            HttpResponse response = SimpleHTTPClient.getInstance().doGet(statusUrl, Collections.emptyMap());
            Assert.assertTrue(response != null && response.getResponseCode() == 200
                            && response.getData() != null && !response.getData().isBlank(),
                    "Unable to read delayed backend completion status for request '" + requestId + "': "
                            + (response == null ? "null" : response.getResponseCode() + " / " + response.getData()));
            return new JSONObject(response.getData()).optBoolean("completed", false);
        }, Boolean.TRUE::equals);
        Assert.assertEquals(completed, Boolean.TRUE,
                "The backend did not finish the delayed response after the gateway caller timed out for request '"
                        + requestId + "'");
    }

    /** Sends one GET with duplicate headers in the declared order, for backend-observed wire-order assertions. */
    @When("I invoke the API at gateway context {string} once with access token {string} and repeated request header {string} values in order:")
    public void invokeOnceWithRepeatedRequestHeaders(String context, String accessToken, String headerName,
                                                     DataTable values) throws IOException {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        String endpointUrl = Utils.getBaseGatewayUrl() + (resolvedContext.startsWith("/") ? "" : "/")
                + resolvedContext;
        String token = TestContext.resolve(accessToken).toString();
        Map<String, String> requestHeaders = new HashMap<>();
        requestHeaders.put("Authorization", "Bearer " + token);
        List<Header> repeatedHeaders = values.asList(String.class).stream()
                .map(value -> (Header) new BasicHeader(headerName, Utils.resolveContextPlaceholders(value)))
                .collect(Collectors.toList());
        Assert.assertFalse(repeatedHeaders.isEmpty(), "At least one repeated header value is required");
        Requests.execute(() -> SimpleHTTPClient.getInstance().doGet(endpointUrl, requestHeaders, repeatedHeaders));
    }

    /** Checks exact repeated-header values in the raw request metadata reflected by the backend. */
    @Then("The backend request's repeated {string} header values should be in this order:")
    public void backendRepeatedHeaderValuesShouldBeInOrder(String headerName, DataTable expectedValues) {

        Object value = TestContext.get(HTTP_RESPONSE_KEY);
        Assert.assertTrue(value instanceof HttpResponse, "Gateway invocation produced no HTTP response");
        HttpResponse response = (HttpResponse) value;
        Assert.assertEquals(response.getResponseCode(), 200,
                "Expected the reflection backend to respond successfully: " + response.getData());
        JSONObject body = new JSONObject(response.getData());
        JSONArray rawHeaders = body.optJSONArray("rawHeaders");
        Assert.assertNotNull(rawHeaders, "Reflection backend response omitted raw request headers");
        Assert.assertEquals(rawHeaders.length() % 2, 0, "Backend rawHeaders must contain name/value pairs");
        List<String> actualValues = new ArrayList<>();
        for (int i = 0; i < rawHeaders.length(); i += 2) {
            if (headerName.equalsIgnoreCase(rawHeaders.getString(i))) {
                actualValues.add(rawHeaders.getString(i + 1));
            }
        }
        List<String> expected = expectedValues.asList(String.class);
        Assert.assertEquals(actualValues, expected,
                "Backend did not receive the repeated " + headerName + " values in the expected order");
    }

    /** {@link #execute(CurlOption.HttpMethod, String, Map, String, String, boolean)} for a normalized request. */
    private HttpResponse execute(CurlOption.HttpMethod method, String endpointUrl, Map<String, String> headers,
                                 String payload, String contentType) throws IOException {
        return execute(method, endpointUrl, headers, payload, contentType, false);
    }

    /** {@link #execute(CurlOption.HttpMethod, String, Map, String, String)} defaulting to a JSON content type. */
    private HttpResponse execute(CurlOption.HttpMethod method, String endpointUrl, Map<String, String> headers,
                                 String payload) throws IOException {
        return execute(method, endpointUrl, headers, payload, Constants.CONTENT_TYPES.APPLICATION_JSON);
    }

    /**
     * A large request body must NOT bypass gateway authentication: a POST of a {@code sizeKb}-KB body with an invalid
     * bearer token is rejected, regardless of size. Ports InvalidAuthTokenLargePayloadTestCase — which uploads 1KB /
     * 100KB / 1MB files with a bad token and asserts the upload is rejected. A 401 response proves rejection
     * directly. The only accepted transport failure is a recognized socket close while the client is uploading
     * (reset, broken pipe, or remote abort), which can occur when the gateway rejects before consuming the body.
     * Timeouts, protocol errors, and unrelated I/O failures fail this step. A single shot (no retry) keeps a
     * connection reset from being masked as a timeout.
     */
    @When("I invoke the API at gateway context {string} with method {string} using access token {string} and a {int} KB payload expecting authentication rejection")
    public void invokeLargePayloadExpectAuthRejection(String context, String httpMethod, String token, int sizeKb)
            throws Exception {
        String resolvedContext = Utils.resolveContextPlaceholders(context);
        String actualToken = TestContext.resolve(token).toString();
        String endpointUrl = Utils.getBaseGatewayUrl() + (resolvedContext.startsWith("/") ? "" : "/") + resolvedContext;
        Map<String, String> headers = new HashMap<>();
        headers.put("Authorization", "Bearer " + actualToken);
        char[] buf = new char[sizeKb * 1024];
        java.util.Arrays.fill(buf, 'A');
        try {
            HttpResponse response = execute(CurlOption.HttpMethod.valueOf(httpMethod.toUpperCase()), endpointUrl,
                    headers, new String(buf), Constants.CONTENT_TYPES.APPLICATION_JSON);
            Assert.assertEquals(response.getResponseCode(), 401,
                    "A " + sizeKb + "KB payload with an invalid token must be rejected with 401, got "
                            + response.getResponseCode() + ": " + response.getData());
        } catch (IOException e) {
            Assert.assertTrue(isExpectedUploadRejectionClose(e),
                    "Large invalid-token request failed for a reason other than an authentication-related socket "
                            + "close: " + describeIOExceptionChain(e));
        }
    }

    /**
     * Only treats explicit peer-close errors during upload as the gateway rejecting the request before consuming
     * its body. Other IOExceptions (including timeouts, refused connections, DNS/routing errors, and protocol
     * failures) are not evidence of authentication enforcement.
     */
    private boolean isExpectedUploadRejectionClose(IOException exception) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (!(cause instanceof SocketException)) {
                continue;
            }
            String message = String.valueOf(cause.getMessage()).toLowerCase(Locale.ROOT);
            if (message.contains("connection reset") || message.contains("reset by peer")
                    || message.contains("broken pipe") || message.contains("connection aborted")
                    || message.contains("forcibly closed by remote host")
                    || message.contains("connection closed by peer")) {
                return true;
            }
        }
        return false;
    }

    private String describeIOExceptionChain(IOException exception) {
        List<String> descriptions = new ArrayList<>();
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            descriptions.add(cause.getClass().getSimpleName() + ": " + cause.getMessage());
        }
        return String.join(" <- ", descriptions);
    }

    /**
     * Fails with a clear message if a retried invocation never reached the expected status before the deadline.
     * Asserts on the last response the loop actually captured (not the shared context key), so a persistent
     * throw ({@code last == null}) is reported distinctly from a persistent wrong status.
     */
    private void assertReachedExpectedStatus(HttpResponse last, int expectedStatus) {
        Assert.assertNotNull(last, "No response was captured while waiting for status " + expectedStatus
                + " within the deadline — every attempt threw (gateway unreachable, or a bad token/key context key).");
        Assert.assertEquals(last.getResponseCode(), expectedStatus,
                "API did not return " + expectedStatus + " within the deadline; last response: " + last.getData());
    }

    /**
     * THE retry envelope for the invocation steps here: attempts until the expected status or the shared ceiling,
     * then asserts. Delegates the loop to {@link Utils#retryUntil} so no step hand-rolls the deadline, pacing and
     * exception policy again — 18 near-identical loops used to, and one had already drifted off the shared ceiling
     * onto a hardcoded window.
     *
     * <p>Its second job is to make unexpected 401s observable without changing the retry contract. Every 401
     * response while polling for another status is logged with a masked credential identity; a final 401 also
     * receives the terminal summary. This exposes transient authorization propagation failures that would
     * otherwise disappear when a later retry succeeds.
     *
     * @param what                 what is being invoked, for the diagnostic (typically the resolved context)
     * @param credentialContextKey context key of the token/API key presented, or {@code null} when unauthenticated
     */
    private void invokeUntilStatus(String what, String credentialContextKey, int expectedStatus, int timeoutSeconds,
                                   Utils.RetryAttempt<HttpResponse> attempt) throws Exception {

        long started = System.currentTimeMillis();
        AtomicInteger attemptsWithResponse = new AtomicInteger();
        HttpResponse last = Utils.retryUntil(timeoutSeconds * 1000L, () -> {
            HttpResponse response = attempt.attempt();
            int attemptNumber = attemptsWithResponse.incrementAndGet();
            if (response != null && response.getResponseCode() == 401 && expectedStatus != 401) {
                Utils.logUnexpectedAuthRejectionAttempt(what, credentialContextKey,
                        credentialForDiagnostic(credentialContextKey), response.getData(), attemptNumber,
                        System.currentTimeMillis() - started);
            }
            return response;
        }, response -> response.getResponseCode() == expectedStatus);
        if (last != null && last.getResponseCode() == 401 && expectedStatus != 401) {
            Utils.logAuthRejection(what, credentialContextKey, credentialForDiagnostic(credentialContextKey),
                    last.getResponseCode(), last.getData(), System.currentTimeMillis() - started);
        }
        assertReachedExpectedStatus(last, expectedStatus);
    }

    /** Resolves a credential for the diagnostic ONLY — never throws, because a diagnostic must not fail a test. */
    private static String credentialForDiagnostic(String contextKey) {
        if (contextKey == null) {
            return null;
        }
        try {
            return TestContext.resolve(contextKey).toString();
        } catch (RuntimeException unresolvable) {
            return null;
        }
    }

    /**
     * Invokes a deployed API a FIXED number of times back-to-back and asserts every response is 200 — used to
     * prove a throttle limit is at least {@code times} per minute (i.e. a burst of {@code times} calls does NOT
     * trip 429). Distinguishes one application-throttle tier from another: pick {@code times} above the LOW
     * tier's limit but at/below the HIGH tier's, so the burst succeeds only when the higher tier is in effect.
     * Every loop iteration sends exactly one HTTP attempt: replaying a GET after a lost response would consume
     * another gateway quota unit while still looking like one invocation to this assertion.
     */
    @When("I invoke the API at gateway context {string} with method {string} using access token {string} and payload {string} {int} times expecting status 200")
    public void invokeApiByContextNTimesExpecting200(String context, String httpMethod, String accessToken,
                                                     String payload, int times) throws Exception {

        invokeApiByContextNTimes(context, httpMethod, accessToken, payload, Constants.CONTENT_TYPES.APPLICATION_JSON,
                Map.of(), times, 0, 200, " (throttle tier change did not raise the limit as expected)");
    }

    /**
     * Spaced form of the fixed-count invocation: every call, including the first, is sent {@code spacingMillis}
     * after the previous request (the previous step's last request for the first call), and each response must
     * carry {@code expectedStatus}. Spacing is what makes an EXACT burst count measurable: the all-in-one gateway
     * reconciles a burst counter on two independent 50 ms replication ticks after a request opens a burst window
     * (synapse-commons ThrottleReplicator / ThrottleWindowReplicator), and requests arriving before both ticks have
     * run are miscounted — refused early on a rolled-over window, or not counted on a first window. Requests spaced
     * well beyond one tick are each counted exactly once.
     */
    @When("I invoke the API at gateway context {string} with method {string} using access token {string} and payload {string} {int} times {int} ms apart expecting status {int}")
    public void invokeApiByContextNTimesSpacedExpecting(String context, String httpMethod, String accessToken,
                                                        String payload, int times, int spacingMillis,
                                                        int expectedStatus) throws Exception {

        Assert.assertTrue(spacingMillis > 0, "A spaced invocation needs a positive spacing; use the back-to-back "
                + "form for unspaced calls.");
        invokeApiByContextNTimes(context, httpMethod, accessToken, payload, Constants.CONTENT_TYPES.APPLICATION_JSON,
                Map.of(), times, spacingMillis, expectedStatus, "");
    }

    private void invokeApiByContextNTimes(String context, String httpMethod, String accessToken, String payload,
                                          String contentType, Map<String, String> extraHeaders, int times,
                                          int spacingMillis, int expectedStatus, String failureHint)
            throws Exception {

        Assert.assertTrue(times > 0, "At least one invocation is required.");
        String resolvedContext = Utils.resolveContextPlaceholders(context);
        long stepStart = System.currentTimeMillis();
        for (int i = 1; i <= times; i++) {
            if (spacingMillis > 0) {
                Utils.pollPause(stepStart, spacingMillis);
            }
            log.info("Fixed-count gateway invocation " + i + "/" + times + " sending one HTTP attempt");
            SimpleHTTPClient client = SimpleHTTPClient.getInstance();
            HttpResponse response = client.withoutAutomaticRetries(() ->
                    client.withoutGeneralErrorRetry(() ->
                            invokeApiByContext(resolvedContext, httpMethod, accessToken, payload, "Authorization",
                                    contentType, extraHeaders)));
            Requests.publishPollResult(response);
            Assert.assertNotNull(response, "Invocation " + i + " of " + times + " never completed (gateway "
                    + "unreachable within the warmup window).");
            Assert.assertEquals(response.getResponseCode(), expectedStatus, "Invocation " + i + " of " + times
                    + " was not " + expectedStatus + failureHint + "; last response: " + response.getData());
        }
    }

    /**
     * Waits for a DevPortal throttle reset to take effect without letting the original quota window expire and
     * falsely produce a 200. Only the same application-throttle 429/900803 is tolerated while the reset event
     * propagates; every other response fails immediately.
     */
    @When("I invoke the API at gateway context {string} with method {string} using access token {string} and payload {string} until the application throttle reset takes effect before the original expiry within {int} seconds")
    public void invokeUntilThrottleResetEffective(String context, String httpMethod, String accessToken, String payload,
                                                  int timeoutSeconds) throws Exception {

        invokeUntilThrottleResetEffective(context, httpMethod, accessToken, payload, null, timeoutSeconds);
    }

    /** Same reset convergence probe with an explicit request content type, used for byte-accurate bandwidth checks. */
    @When("I invoke the API at gateway context {string} with method {string} using access token {string} and payload {string} with content type {string} until the application throttle reset takes effect before the original expiry within {int} seconds")
    public void invokeUntilThrottleResetEffectiveWithContentType(String context, String httpMethod, String accessToken,
                                                                  String payload, String contentType,
                                                                  int timeoutSeconds) throws Exception {

        invokeUntilThrottleResetEffective(context, httpMethod, accessToken, payload, contentType, timeoutSeconds);
    }

    private void invokeUntilThrottleResetEffective(String context, String httpMethod, String accessToken,
                                                   String payload, String contentType, int timeoutSeconds)
            throws Exception {

        Object expiryValue = TestContext.get(ApplicationBaseSteps.THROTTLE_RESET_ORIGINAL_EXPIRY);
        Assert.assertNotNull(expiryValue, "The pre-reset 429/900803 response did not provide nextAccessTime; "
                + "cannot distinguish a real reset from natural quota-window expiry.");
        long expiryMillis = OffsetDateTime.parse(expiryValue.toString(), THROTTLE_EXPIRY_FORMAT)
                .toInstant().toEpochMilli();
        long startMillis = System.currentTimeMillis();
        long deadlineMillis = Math.min(expiryMillis - 500L, startMillis + timeoutSeconds * 1000L);
        Assert.assertTrue(deadlineMillis > startMillis, "The original throttle window expires too soon to verify "
                + "reset propagation safely; nextAccessTime=" + expiryValue);

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        HttpResponse last = null;
        IOException lastTransportError = null;
        while (System.currentTimeMillis() < deadlineMillis) {
            // Only a transport-level IOException is retried; every received response is checked below.
            try {
                last = contentType == null
                        ? invokeApiByContext(resolvedContext, httpMethod, accessToken, payload)
                        : invokeApiByContextWithContentType(resolvedContext, httpMethod, accessToken, payload,
                                contentType);
            } catch (IOException transientError) {
                lastTransportError = transientError;
                log.warn("Transient I/O error while waiting for the application throttle reset; retrying: "
                        + transientError.getMessage());
                Utils.pollPause(startMillis, 500L);
                continue;
            }
            int status = last.getResponseCode();
            if (status == 200) {
                Assert.assertTrue(System.currentTimeMillis() < expiryMillis - 500L,
                        "Throttle reset appeared successful only at the natural quota expiry; nextAccessTime="
                                + expiryValue);
                // nextAccessTime is on the gateway's clock, which the test host's clock can lag, so the 200 must
                // also predate the expiry by the response's own Date header. Date and nextAccessTime both
                // truncate to the second, and a natural-expiry 200 is served at or after the expiry, so its Date
                // is never earlier than nextAccessTime.
                String serverDate = headerValueIgnoringCase(last, "Date");
                Assert.assertTrue(serverDate != null && !serverDate.isBlank(), "The 200 response carries no Date "
                        + "header; the gateway's clock is needed to tell a reset from natural quota expiry");
                long serverNowMillis = OffsetDateTime.parse(serverDate, DateTimeFormatter.RFC_1123_DATE_TIME)
                        .toInstant().toEpochMilli();
                Assert.assertTrue(serverNowMillis < expiryMillis - 500L,
                        "Throttle reset appeared successful only at the natural quota expiry by the gateway's clock; "
                                + "nextAccessTime=" + expiryValue + "; Date=" + serverDate);
                return;
            }
            Assert.assertEquals(status, 429, "Unexpected response while waiting for the application throttle reset: "
                    + status + "; body=" + last.getData());
            Assert.assertEquals(String.valueOf(Utils.extractValueFromPayload(last.getData(), "code")), "900803",
                    "Only the original application-throttle 900803 may be retried while reset propagates; body="
                            + last.getData());
            Utils.pollPause(startMillis, 500L);
        }
        Assert.fail("Application throttle reset did not take effect before the original quota expiry. "
                + "nextAccessTime=" + expiryValue + "; last status="
                + (last == null ? "none" : last.getResponseCode()) + "; last body="
                + (last == null ? "none" : last.getData())
                + (lastTransportError == null ? "" : "; last transport error=" + lastTransportError));
    }

    /**
     * If a bandwidth throttle is first reached near the end of its minute, let that window roll over before
     * starting the reset assertion. The feature then re-triggers the same exact 429 and captures a fresh expiry,
     * leaving enough time to distinguish a reset from natural window expiry.
     *
     * <p>The window rolls over on the gateway's clock, which can drift from the test host's, so the time remaining
     * is measured against the 429 response's own {@code Date} header. That header has one-second resolution and
     * truncates, hence the rollover margin.</p>
     */
    @When("I wait until the current application throttle window has at least {int} seconds remaining")
    public void waitUntilApplicationThrottleWindowHasTime(int minimumSeconds) throws Exception {

        Object responseValue = TestContext.get("httpResponse");
        Assert.assertTrue(responseValue instanceof HttpResponse,
                "Cannot align the throttle window without the preceding gateway response");
        HttpResponse response = (HttpResponse) responseValue;
        Assert.assertEquals(response.getResponseCode(), 429,
                "Throttle-window alignment requires the original 429 response");
        JSONObject error = new JSONObject(response.getData());
        Assert.assertEquals(error.optInt("code", -1), 900803,
                "Throttle-window alignment is only valid for application throttle error 900803");
        String expiry = error.optString("nextAccessTime");
        Assert.assertFalse(expiry.isBlank(), "The 429 response did not include nextAccessTime");
        long expiryMillis = OffsetDateTime.parse(expiry, THROTTLE_EXPIRY_FORMAT).toInstant().toEpochMilli();
        String serverDate = headerValueIgnoringCase(response, "Date");
        Assert.assertTrue(serverDate != null && !serverDate.isBlank(),
                "The 429 response carries no Date header; the gateway's clock is needed to align the throttle window");
        long serverNowMillis = OffsetDateTime.parse(serverDate, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
                .toEpochMilli();
        long millisUntilExpiry = expiryMillis - serverNowMillis;
        if (millisUntilExpiry < minimumSeconds * 1000L) {
            Thread.sleep(Math.max(0L, millisUntilExpiry + THROTTLE_WINDOW_ROLLOVER_MARGIN_MILLIS));
        }
    }

    private HttpResponse invokeApiByContextWithContentType(String resolvedContext, String httpMethod,
                                                           String accessToken, String payload, String contentType)
            throws IOException {

        String actualAccessToken = TestContext.resolve(accessToken).toString();
        String actualPayload = payload == null || payload.isBlank() ? "" : TestContext.resolve(payload).toString();
        String endpointUrl = Utils.getBaseGatewayUrl() + (resolvedContext.startsWith("/") ? "" : "/")
                + resolvedContext;
        Map<String, String> headers = new HashMap<>();
        headers.put("Authorization", "Bearer " + actualAccessToken);
        return execute(CurlOption.HttpMethod.valueOf(httpMethod.toUpperCase()), endpointUrl, headers, actualPayload,
                contentType);
    }

    /**
     * As {@link #invokeApiByContextNTimesExpecting200}, but with an explicit content type and extra request
     * headers on every call.
     *
     * <p>Needed because the analytics scenarios that invoke a FIXED number of times — proving an exact published
     * event count across a collector outage, and proving the sampling weight over a burst — must still stamp
     * their per-scenario correlation header on each call, or the events they produce cannot be told apart from
     * the rest of the block's traffic. The plain N-times variant sends only the bearer token.
     *
     * <p>Header list format and resolution are the same as
     * {@link #invokeApiByContextWithHeadersUntilStatus}: comma-separated {@code name=value}, with
     * {@code {{contextKey}}} placeholders resolved. Resolved ONCE before the loop, so every call in the burst
     * carries the identical correlation value.
     *
     * <p>Shares the single-attempt loop of {@link #invokeApiByContextNTimesExpecting200}: each call is sent exactly
     * once, so a transport failure fails the step instead of replaying a request the gateway may already have
     * handled — a replay would publish a second analytics event and corrupt the exact counts asserted after it.
     */
    @When("I invoke the API at gateway context {string} with method {string} using access token {string} and payload {string} with content type {string} and request headers {string} {int} times expecting status 200")
    public void invokeApiByContextWithHeadersNTimesExpecting200(String context, String httpMethod,
                                                                String accessToken, String payload,
                                                                String contentType, String headerList, int times)
            throws Exception {

        invokeApiByContextNTimes(context, httpMethod, accessToken, payload, contentType, parseHeaderList(headerList),
                times, 0, 200, "");
    }

    /**
     * Invokes a load-balanced API {@code times} times back-to-back and asserts the responses ROUND-ROBIN across
     * the given comma-separated backend markers (a distinguishing substring of each member's body, e.g.
     * {@code File 1,File 2,File 3}). Asserts three things, in increasing strength:
     * <ol>
     *   <li>every call is 200 and its body matches EXACTLY ONE marker (an ambiguous marker set is a test bug,
     *       not a product result, so it fails loudly);</li>
     *   <li>every marker is reached at least once — the load really is distributed across all members;</li>
     *   <li>every window of N CONSECUTIVE responses (N = marker count) contains all N distinct markers.</li>
     * </ol>
     * (3) is the order property, and it is deliberately phrased to be START-OFFSET INDEPENDENT: the gateway's
     * round-robin cursor position when the counted calls begin is not knowable (a preceding readiness poll has
     * already advanced it), so asserting a fixed sequence would be flaky. The sliding-window property holds for
     * ANY rotation of a round-robin sequence, yet fails immediately if the distribution degenerates to one or two
     * endpoints or repeats a member within a cycle — which "all members are reachable" alone does not catch.
     * Each call is retried only until it COMPLETES (transient warm-up IOException), never until it matches, so a
     * wrong body is never polled away.
     */
    @When("I invoke the API at gateway context {string} with method {string} using access token {string} {int} times round-robin across backend markers {string}")
    public void invokeApiByContextRoundRobin(String context, String httpMethod, String accessToken, int times,
                                             String markersCsv) throws Exception {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        String[] markers = Utils.resolveContextPlaceholders(markersCsv).split("\\s*,\\s*");
        Assert.assertTrue(markers.length >= 2, "A round-robin assertion needs at least two backend markers, got: "
                + markersCsv);
        Assert.assertTrue(times >= markers.length, "Need at least as many invocations (" + times + ") as markers ("
                + markers.length + ") to observe a full round-robin cycle.");

        String[] observed = new String[times];
        for (int i = 0; i < times; i++) {
            final int call = i + 1;
            HttpResponse response = Utils.retryUntil(Constants.RUNTIME_PROPAGATION_TIMEOUT,
                    () -> invokeApiByContext(resolvedContext, httpMethod, accessToken, ""),
                    completed -> true);
            Assert.assertNotNull(response, "Invocation " + call + " of " + times + " never completed (gateway "
                    + "unreachable within the warmup window).");
            Assert.assertEquals(response.getResponseCode(), 200, "Invocation " + call + " of " + times
                    + " was not 200; body: " + response.getData());
            String body = response.getData() == null ? "" : response.getData();
            String matched = null;
            for (String marker : markers) {
                if (body.contains(marker)) {
                    Assert.assertNull(matched, "Invocation " + call + " body matches MORE THAN ONE backend marker ('"
                            + matched + "' and '" + marker + "') — the markers are not mutually exclusive: " + body);
                    matched = marker;
                }
            }
            Assert.assertNotNull(matched, "Invocation " + call + " of " + times + " reached no known backend; "
                    + "expected the body to carry one of " + String.join(", ", markers) + " but got: " + body);
            observed[i] = matched;
        }

        List<String> trail = Arrays.asList(observed);
        String trace = String.join(" -> ", observed);
        for (String marker : markers) {
            Assert.assertTrue(trail.contains(marker),
                    "Backend '" + marker + "' was never reached over " + times + " calls — the load is NOT "
                            + "distributed across every member. Observed: " + trace);
        }
        int window = markers.length;
        for (int start = 0; start + window <= times; start++) {
            Set<String> inWindow = new HashSet<>(trail.subList(start, start + window));
            Assert.assertEquals(inWindow.size(), window, "Round-robin broke down: calls " + (start + 1) + ".."
                    + (start + window) + " did not reach " + window + " DISTINCT backends. Observed: " + trace);
        }
    }

    /**
     * Invokes a deployed API using an access token, addressing it by its full gateway context path (the
     * {@code context} field returned by the Publisher API, which already carries the {@code /t/<tenant>}
     * prefix for tenant APIs) — so no tenant prefix is added here. Use this when the path was captured from
     * an API's {@code context}; use the {@code at path} variant when supplying a bare super-tenant path.
     */
    @When("I invoke the API at gateway context {string} with method {string} using access token {string} and payload {string} until response status code becomes {int} within {int} seconds")
    public void invokeApiByContextUntilStatus(String context, String httpMethod, String accessToken, String payload,
                                              int expectedStatus, int timeoutSeconds) throws Exception {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        // The envelope floors the wait at the global propagation window: a freshly published API's gateway route
        // can take longer than a short per-step value to become routable, especially under load. The feature's
        // value can still request MORE than the floor.
        invokeUntilStatus(resolvedContext, accessToken, expectedStatus, timeoutSeconds,
                () -> invokeApiByContext(resolvedContext, httpMethod, accessToken, payload));
    }

    /**
     * Exercises the request-shape matrix for the templated-context regression in one scenario. The table's
     * optional Accept value is omitted when blank, so it can preserve both the current JSON request and the
     * legacy XML-negotiated request without duplicating API setup. Each response is checked for the customer
     * returned by the backend, rather than treating a successful status as sufficient.
     */
    @When("I invoke the API at gateway context {string} with access token {string} using these request variants:")
    public void invokeApiUsingRequestVariants(String context, String accessToken, DataTable variants) throws Exception {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        String actualAccessToken = TestContext.resolve(accessToken).toString();
        for (Map<String, String> variant : variants.asMaps(String.class, String.class)) {
            String suffix = variant.get("pathSuffix");
            String accept = variant.get("accept");
            String responseFormat = variant.get("responseFormat");
            String expectedId = variant.get("id");
            String expectedName = variant.get("name");
            String endpointUrl = Utils.getBaseGatewayUrl()
                    + (resolvedContext.startsWith("/") ? "" : "/") + resolvedContext + suffix;
            Map<String, String> headers = new HashMap<>();
            headers.put("Authorization", "Bearer " + actualAccessToken);
            if (accept != null && !accept.isBlank()) {
                headers.put("Accept", accept);
            }

            HttpResponse response = Utils.retryUntil(60_000L,
                    () -> execute(CurlOption.HttpMethod.GET, endpointUrl, headers, null),
                    candidate -> candidate.getResponseCode() == 200);
            assertReachedExpectedStatus(response, 200);
            if ("json".equalsIgnoreCase(responseFormat)) {
                JSONObject body = new JSONObject(response.getData());
                Assert.assertEquals(String.valueOf(body.get("id")), expectedId,
                        "Unexpected customer id for request variant " + variant);
                Assert.assertEquals(body.getString("name"), expectedName,
                        "Unexpected customer name for request variant " + variant);
            } else if ("xml".equalsIgnoreCase(responseFormat)) {
                String body = response.getData();
                Assert.assertTrue(body.contains("<id>" + expectedId + "</id>"),
                        "XML response did not contain the expected customer id for request variant " + variant
                                + ": " + body);
                Assert.assertTrue(body.contains("<name>" + expectedName + "</name>"),
                        "XML response did not contain the expected customer name for request variant " + variant
                                + ": " + body);
            } else {
                Assert.fail("Unsupported responseFormat in request variant table: " + responseFormat);
            }
        }
    }

    /**
     * Performs one invocation after the feature has established gateway readiness. Unlike the polling form, this
     * exposes the first response unchanged so an eventual retry cannot mask a regression in the behavior under test.
     */
    @When("I invoke the API at gateway context {string} once with method {string} using access token {string} and payload {string}")
    public void invokeApiByContextOnce(String context, String httpMethod, String accessToken, String payload)
            throws IOException {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        invokeApiByContext(resolvedContext, httpMethod, accessToken, payload);
    }

    /** Context key under which a timed invocation records its wall-clock duration for a following assertion. */
    private static final String LAST_INVOCATION_ELAPSED_MILLIS_KEY = "lastInvocationElapsedMillis";

    /**
     * Same single invocation as above, but also records elapsed wall-clock time so a following step can assert
     * whether the call returned quickly or paid a full upstream timeout — e.g. to distinguish a model-failover
     * {@code suspendDuration} skip (fast) from a genuine retry against the target endpoint (slow, bounded by its
     * {@code requestTimeout}). Not for throughput measurement: this times one call end-to-end over the network,
     * including client/connection overhead, so assertions on it should use thresholds well clear of that noise.
     */
    @When("I invoke the API at gateway context {string} once with method {string} using access token {string} and payload {string}, timing the call")
    public void invokeApiByContextOnceTimingTheCall(String context, String httpMethod, String accessToken,
                                                     String payload) throws IOException {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        long started = System.currentTimeMillis();
        invokeApiByContext(resolvedContext, httpMethod, accessToken, payload);
        TestContext.set(LAST_INVOCATION_ELAPSED_MILLIS_KEY, System.currentTimeMillis() - started);
    }

    /** Asserts the last {@code timing the call} invocation returned faster than a threshold (e.g. a suspended
     *  target model was skipped rather than retried). */
    @Then("The last invocation should have taken less than {int} milliseconds")
    public void lastInvocationShouldHaveTakenLessThan(int maxMillis) {
        long elapsed = requireLastInvocationElapsedMillis();
        Assert.assertTrue(elapsed < maxMillis,
                "Expected the last timed invocation to complete in under " + maxMillis + " ms, but it took "
                        + elapsed + " ms");
    }

    /** Asserts the last {@code timing the call} invocation took at least a threshold (e.g. a target model was
     *  genuinely retried and paid its own {@code requestTimeout}, rather than being skipped as suspended). */
    @Then("The last invocation should have taken at least {int} milliseconds")
    public void lastInvocationShouldHaveTakenAtLeast(int minMillis) {
        long elapsed = requireLastInvocationElapsedMillis();
        Assert.assertTrue(elapsed >= minMillis,
                "Expected the last timed invocation to take at least " + minMillis + " ms, but it took only "
                        + elapsed + " ms");
    }

    private long requireLastInvocationElapsedMillis() {
        Object value = TestContext.get(LAST_INVOCATION_ELAPSED_MILLIS_KEY);
        Assert.assertNotNull(value, "No invocation has been timed yet (use the \"...timing the call\" step first)");
        return ((Number) value).longValue();
    }

    /**
     * Blocks for a fixed duration. For a pure time-based gate with no product signal to poll — e.g. letting a
     * model-failover {@code suspendDuration} window expire — there is nothing to await, so a bounded sleep is the
     * correct primitive (the §4 "wait, never sleep" rule targets replacing a POLLABLE readiness condition with a
     * guessed delay; this precedent already exists for asserting an absence over a fixed window, see
     * {@code LoggingSteps#controlPlaneLogFileShouldNotGainLine}). Do not reuse this for anything pollable.
     */
    @When("I wait for {int} seconds")
    public void iWaitForSeconds(int seconds) throws InterruptedException {
        Thread.sleep(seconds * 1000L);
    }

    /**
     * Asserts the exact outcome of a matrix invocation, pinning the backend dispatch whenever the expected outcome
     * is successful. Negative scope cases intentionally assert only the exact denial status because the request must
     * not reach the backend.
     */
    @Then("The gateway invocation should return HTTP {int} and, when successful, identify method {string} and path {string}")
    public void gatewayInvocationShouldReturnStatusAndBackendDispatch(int expectedStatus, String expectedMethod,
                                                                       String expectedPath) {

        Object value = TestContext.get(HTTP_RESPONSE_KEY);
        Assert.assertTrue(value instanceof HttpResponse,
                "Gateway invocation produced no HTTP response for expected status " + expectedStatus);
        HttpResponse response = (HttpResponse) value;
        Assert.assertEquals(response.getResponseCode(), expectedStatus,
                "Unexpected gateway response: " + response.getData());
        if (expectedStatus >= 200 && expectedStatus < 300) {
            Assert.assertTrue(response.getData() != null && !response.getData().isBlank(),
                    "Successful gateway response had no backend dispatch body");
            JSONObject body = new JSONObject(response.getData());
            Assert.assertEquals(body.optString("method"), expectedMethod,
                    "Gateway dispatched a different HTTP method than requested");
            Assert.assertEquals(body.optString("path"), expectedPath,
                    "Gateway dispatched to an unexpected backend path");
        }
    }

    /** One-shot content-type variant for empty-body mediation assertions after an explicit readiness gate. */
    @When("I invoke the API at gateway context {string} once with method {string} using access token {string} and payload {string} with content type {string}")
    public void invokeApiByContextOnceWithContentType(String context, String httpMethod, String accessToken,
                                                       String payload, String contentType) throws IOException {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        invokeApiByContextWithContentType(resolvedContext, httpMethod, accessToken, payload, contentType);
    }

    /**
     * Polls a throttled invocation while accepting only the expected terminal status or one explicitly allowed
     * interim status. This is useful for proving a throttle-window transition (429 → 200, or 200 → 429) without
     * allowing unrelated gateway errors to be retried away.
     */
    @When("I invoke the API at gateway context {string} with method {string} using access token {string} and payload {string} until response status code becomes {int} allowing interim statuses {string} within {int} seconds")
    public void invokeApiByContextUntilStatusAllowingInterim(String context, String httpMethod, String accessToken,
                                                             String payload, int expectedStatus,
                                                             String interimStatusesCsv,
                                                             int timeoutSeconds) throws Exception {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        Set<Integer> interimStatuses = Arrays.stream(interimStatusesCsv.split(","))
                .map(String::trim).map(Integer::parseInt).collect(Collectors.toSet());
        Assert.assertFalse(interimStatuses.isEmpty(), "At least one explicit interim HTTP status is required.");
        Assert.assertFalse(interimStatuses.contains(expectedStatus), "The terminal status cannot also be interim.");
        HttpResponse last = Utils.retryUntilWithInterval(timeoutSeconds * 1000L, 1000L,
                () -> invokeApiByContext(resolvedContext, httpMethod, accessToken, payload), response -> {
                    int status = response.getResponseCode();
                    Assert.assertTrue(status == expectedStatus || interimStatuses.contains(status),
                            "Unexpected gateway status while waiting for " + expectedStatus + " (only "
                                    + interimStatuses + " are allowed interim statuses): " + status + "; body: "
                                    + response.getData());
                    return status == expectedStatus;
                });
        assertReachedExpectedStatus(last, expectedStatus);
    }

    /**
     * Sends a bounded number of distinct gateway requests after a throttle boundary. Every pre-throttle response
     * must be one of the explicitly allowed statuses; unlike retrying one request, this preserves the product's
     * eventual-throttle contract without accepting unrelated errors or hiding the number of follow-up attempts.
     */
    @When("I invoke the API at gateway context {string} with method {string} using access token {string} and payload {string} up to {int} additional times until status code becomes {int} allowing interim statuses {string} at {int} ms interval")
    public void invokeApiByContextUntilStatusWithinAdditionalAttempts(String context, String httpMethod,
                                                                      String accessToken, String payload,
                                                                      int maxAttempts, int expectedStatus,
                                                                      String interimStatusesCsv,
                                                                      int intervalMillis) throws Exception {

        Assert.assertTrue(maxAttempts > 0, "At least one additional gateway attempt is required.");
        Assert.assertTrue(intervalMillis >= 0, "The gateway attempt interval cannot be negative.");
        String resolvedContext = Utils.resolveContextPlaceholders(context);
        Set<Integer> interimStatuses = Arrays.stream(interimStatusesCsv.split(","))
                .map(String::trim).map(Integer::parseInt).collect(Collectors.toSet());
        Assert.assertFalse(interimStatuses.isEmpty(), "At least one explicit interim HTTP status is required.");
        Assert.assertFalse(interimStatuses.contains(expectedStatus), "The terminal status cannot also be interim.");

        long pollStart = System.currentTimeMillis();
        HttpResponse last = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            last = invokeApiByContext(resolvedContext, httpMethod, accessToken, payload);
            Assert.assertNotNull(last, "Throttle follow-up invocation " + attempt + " of " + maxAttempts
                    + " did not produce an HTTP response.");
            int status = last.getResponseCode();
            if (status == expectedStatus) {
                return;
            }
            Assert.assertTrue(interimStatuses.contains(status), "Unexpected gateway status on throttle follow-up "
                    + attempt + " of " + maxAttempts + ": expected " + expectedStatus + " or one of "
                    + interimStatuses + ", got " + status + "; body: " + last.getData());
            if (attempt < maxAttempts && intervalMillis > 0) {
                Utils.pollPause(pollStart, intervalMillis);
            }
        }
        Assert.fail("Gateway did not return " + expectedStatus + " within " + maxAttempts
                + " additional invocation(s); last status=" + (last == null ? "null" : last.getResponseCode())
                + "; body=" + (last == null ? "null" : last.getData()));
    }

    /** HTTP counterpart for parity contracts that explicitly exercise the gateway's non-TLS listener. */
    @When("I invoke the API at HTTP gateway context {string} with method {string} using access token {string} and payload {string} with content type {string} and request header {string} set to {string} until response status code becomes {int} within {int} seconds")
    public void invokeApiByHttpContextUntilStatus(String context, String httpMethod, String accessToken, String payload,
                                                  String contentType, String headerName, String headerValue,
                                                  int expectedStatus, int timeoutSeconds) throws Exception {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        String token = TestContext.resolve(accessToken).toString();
        String body = Utils.resolveContextPlaceholders(payload);
        String endpointUrl = Utils.getBaseGatewayHttpUrl()
                + (resolvedContext.startsWith("/") ? "" : "/") + resolvedContext;
        Map<String, String> headers = new HashMap<>();
        headers.put("Authorization", "Bearer " + token);
        if (headerName != null && !headerName.isBlank()) {
            headers.put(headerName, Utils.resolveContextPlaceholders(headerValue));
        }
        invokeUntilStatus(endpointUrl, accessToken, expectedStatus, timeoutSeconds,
                () -> execute(CurlOption.HttpMethod.valueOf(httpMethod.toUpperCase()), endpointUrl, headers,
                        body, contentType));
    }

    /**
     * SETTLE-WINDOW counterpart of the until-status invoke: re-invokes throughout the window and asserts EVERY
     * response is {@code expectedStatus}, failing on the first deviation. An until-status poll cannot express this
     * — it stops at the first matching response, so a status that is merely *transiently* right (a backend still
     * quiescing, an endpoint suspension about to lapse) passes it. Where the claim is "this status is now the
     * ENFORCED steady state", the assertion has to survive time.
     *
     * <p>Used by the endpoint-certificate arc after the certificate is deleted: legacy re-probed 3 times, 2s apart,
     * to be sure the post-delete 500 was enforcement and not a transient. Paces with {@link Utils#pollPause} (never
     * a bare {@code Thread.sleep} — §4/§15) and publishes each response, so the feature may also assert on the last.
     * Probes at both ENDS of the window inclusive (t=0 and t={@code seconds}), so the asserted span is the full
     * window the step name promises rather than one pause-interval short of it.
     */
    @When("I invoke the API at gateway context {string} with method {string} using access token {string} and the response status code should remain {int} for {int} seconds")
    public void invokeApiByContextStatusShouldRemain(String context, String httpMethod, String accessToken,
                                                     int expectedStatus, int seconds) throws Exception {
        invokeApiByContextShouldRemain(context, httpMethod, accessToken, expectedStatus, null, seconds);
    }

    /**
     * As the status settle window, but EVERY probe must also carry {@code expectedBody} — for claims where two
     * upstreams answer the same status and only the body tells them apart.
     */
    @When("I invoke the API at gateway context {string} with method {string} using access token {string} and the response should remain status {int} containing {string} for {int} seconds")
    public void invokeApiByContextStatusAndBodyShouldRemain(String context, String httpMethod, String accessToken,
                                                            int expectedStatus, String expectedBody, int seconds)
            throws Exception {
        invokeApiByContextShouldRemain(context, httpMethod, accessToken, expectedStatus,
                Utils.resolveContextPlaceholders(expectedBody), seconds);
    }

    private void invokeApiByContextShouldRemain(String context, String httpMethod, String accessToken,
                                                int expectedStatus, String expectedBody, int seconds)
            throws Exception {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        long pollStart = System.currentTimeMillis();
        long end = pollStart + seconds * 1000L;
        int probe = 0;
        while (true) {
            probe++;
            // A transient connectivity blip during the window is not a status deviation, so each probe is retried
            // only until it COMPLETES (any status) — the same warm-up guard the burst steps use.
            HttpResponse response = Utils.retryUntil(Constants.RUNTIME_PROPAGATION_TIMEOUT,
                    () -> invokeApiByContext(resolvedContext, httpMethod, accessToken, ""),
                    completed -> true);
            Assert.assertNotNull(response, "Probe " + probe + " of the settle window never completed (gateway "
                    + "unreachable).");
            Assert.assertEquals(response.getResponseCode(), expectedStatus, "Probe " + probe + " of the "
                    + seconds + "s settle window returned " + response.getResponseCode() + " instead of "
                    + expectedStatus + " — the status is NOT the enforced steady state; body: "
                    + response.getData());
            if (expectedBody != null) {
                Assert.assertTrue(response.getData() != null && response.getData().contains(expectedBody),
                        "Probe " + probe + " of the " + seconds + "s settle window lacks '" + expectedBody
                                + "'; body: " + response.getData());
            }
            // Deadline checked BEFORE pausing, so the pause only ever precedes a probe that will actually run.
            // Pausing first (a do/while on the same deadline) both idled out the tail of the window and left the
            // LAST probe one interval short of it — a "remains for 10s" claim verified only to t=8s.
            if (System.currentTimeMillis() >= end) {
                break;
            }
            Utils.pollPause(pollStart, Constants.RETRY_INTERVAL_TIME);
        }
    }

    /**
     * Invokes a deployed API at its full gateway context using a RAW (un-normalized) path, so a percent-encoded
     * segment (e.g. {@code %28}/{@code %29}) is sent to the gateway verbatim rather than being decoded by the
     * HTTP client. GET only. Needed to test the gateway's routing of an encoded URI path segment — the default
     * invoke lets Apache HttpClient normalize/decode the path before it reaches the gateway. Retries until the
     * expected status (transient IOExceptions only), then asserts.
     */
    @When("I invoke the API at raw gateway context {string} using access token {string} until response status code becomes {int} within {int} seconds")
    public void invokeApiByRawContextUntilStatus(String context, String accessToken, int expectedStatus,
                                                 int timeoutSeconds) throws Exception {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        invokeUntilStatus(resolvedContext, accessToken, expectedStatus, timeoutSeconds,
                () -> invokeApiByRawContext(resolvedContext, accessToken));
    }

    /** GET a full gateway context with the raw (un-normalized) path; publishes the response to {@code httpResponse}. */
    private HttpResponse invokeApiByRawContext(String resolvedContext, String accessToken) throws IOException {

        String actualAccessToken = TestContext.resolve(accessToken).toString();
        // Join base + context with exactly one slash. The default invoke relies on the client's URI
        // normalization to collapse a "//", but doGetRaw disables normalization, so a double slash would reach
        // the gateway verbatim and be rejected as "Invalid URL".
        String base = Utils.getBaseGatewayUrl();
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        String endpointUrl = base + (resolvedContext.startsWith("/") ? "" : "/") + resolvedContext;
        Map<String, String> headers = new HashMap<>();
        headers.put("Authorization", "Bearer " + actualAccessToken);
        return execute(CurlOption.HttpMethod.GET, endpointUrl, headers, "",
                Constants.CONTENT_TYPES.APPLICATION_JSON, true);
    }

    /**
     * Invokes a deployed API at its full gateway context with NO Authorization header, retrying until the
     * expected status. Used for prototyped APIs (invocable without a subscription/token → 200) and as the
     * negative for a normal secured API (no token → 401).
     */
    @When("I invoke the API at gateway context {string} with method {string} without authentication until response status code becomes {int} within {int} seconds")
    public void invokeApiByContextNoAuthUntilStatus(String context, String httpMethod, int expectedStatus,
                                                     int timeoutSeconds) throws Exception {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        String endpointUrl = Utils.getBaseGatewayUrl() + (resolvedContext.startsWith("/") ? "" : "/") + resolvedContext;
        invokeUntilStatus(resolvedContext, null, expectedStatus, timeoutSeconds,
                () -> execute(CurlOption.HttpMethod.valueOf(httpMethod.toUpperCase()), endpointUrl,
                        new HashMap<>(), ""));
    }

    /**
     * Invokes a deployed API with a request body and explicit Content-Type but NO Authorization header, retrying
     * until the expected status. This is the body-bearing counterpart to
     * {@link #invokeApiByContextNoAuthUntilStatus(String, String, int, int)}; both use the same invocation funnel
     * and readiness/error handling. Used when an authType-None operation must prove that an unauthenticated request
     * reaches a body parser (for example, malformed XML through the jsonToXML message builder).
     */
    @When("I invoke the API at gateway context {string} with method {string} without authentication and payload {string} with content type {string} until response status code becomes {int} within {int} seconds")
    public void invokeApiByContextNoAuthWithPayloadUntilStatus(String context, String httpMethod, String payload,
                                                               String contentType, int expectedStatus,
                                                               int timeoutSeconds) throws Exception {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        String actualPayload = TestContext.resolve(payload).toString();
        String endpointUrl = Utils.getBaseGatewayUrl() + (resolvedContext.startsWith("/") ? "" : "/")
                + resolvedContext;
        invokeUntilStatus(resolvedContext, null, expectedStatus, timeoutSeconds,
                () -> execute(CurlOption.HttpMethod.valueOf(httpMethod.toUpperCase()), endpointUrl,
                        new HashMap<>(), actualPayload, contentType));
    }

    /**
     * Sends a CORS pre-flight: an OPTIONS request carrying the {@code Origin} and {@code Access-Control-Request-Method}
     * headers (the two headers a browser sends before a cross-origin call), with NO Authorization header, retrying
     * until the expected status. The gateway's CORS handler matches the resource by the requested method and either
     * answers the pre-flight itself (CORS enabled → 200 with the Access-Control-Allow-* headers) or, if the resource
     * declares an explicit OPTIONS method, routes it to the backend. Without the Access-Control-Request-Method header
     * the handler finds no acceptable resource and returns 405, so a real pre-flight MUST send it.
     */
    @When("I send a CORS preflight to gateway context {string} with origin {string} and request method {string} until response status code becomes {int} within {int} seconds")
    public void sendCorsPreflightUntilStatus(String context, String origin, String requestMethod, int expectedStatus,
                                             int timeoutSeconds) throws Exception {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        String endpointUrl = Utils.getBaseGatewayUrl() + (resolvedContext.startsWith("/") ? "" : "/") + resolvedContext;
        Map<String, String> headers = new HashMap<>();
        headers.put("Origin", origin);
        headers.put("Access-Control-Request-Method", requestMethod);
        invokeUntilStatus(resolvedContext, null, expectedStatus, timeoutSeconds,
                () -> execute(CurlOption.HttpMethod.OPTIONS, endpointUrl, new HashMap<>(headers), ""));
    }

    /**
     * Pre-flight variant of {@link #sendCorsPreflightUntilStatus} that retries until a given RESPONSE HEADER
     * carries an expected value, not merely until a status. Needed when a CORS config CHANGE is under test: the
     * pre-flight answers 200 both before and after the change, so an until-status poll would return the STALE
     * response the instant it fired and the following assertions would race the gateway's artifact propagation.
     * Accepting on the header value is the only condition that actually observes the new config arriving. The
     * header lookup is case-insensitive and the last response is published, so the feature re-asserts it (and every
     * other header of the same response) itself.
     */
    @When("I send a CORS preflight to gateway context {string} with origin {string} and request method {string} until response header {string} becomes {string} within {int} seconds")
    public void sendCorsPreflightUntilHeader(String context, String origin, String requestMethod, String headerName,
                                             String expectedValue, int timeoutSeconds) throws Exception {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        String expected = Utils.resolveContextPlaceholders(expectedValue);
        String endpointUrl = Utils.getBaseGatewayUrl() + (resolvedContext.startsWith("/") ? "" : "/") + resolvedContext;
        Map<String, String> headers = new HashMap<>();
        headers.put("Origin", origin);
        headers.put("Access-Control-Request-Method", requestMethod);
        HttpResponse last = Utils.retryUntil(timeoutSeconds * 1000L,
                () -> execute(CurlOption.HttpMethod.OPTIONS, endpointUrl, new HashMap<>(headers), ""),
                response -> response.getResponseCode() == 200
                        && expected.equals(headerValueIgnoringCase(response, headerName)));
        Requests.publishPollResult(last);
        assertReachedExpectedStatus(last, 200);
        Assert.assertEquals(headerValueIgnoringCase(last, headerName), expected,
                "Pre-flight response header '" + headerName + "' never became '" + expected
                        + "' within the deadline (the CORS config change did not reach the gateway).");
    }

    /** Case-insensitive response-header lookup (null when absent) — HTTP header names are not case-sensitive. */
    private static String headerValueIgnoringCase(HttpResponse response, String headerName) {
        if (response == null || response.getHeaders() == null) {
            return null;
        }
        for (Map.Entry<String, String> entry : response.getHeaders().entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(headerName)) {
                return entry.getValue();
            }
        }
        return null;
    }

    /**
     * Invokes a deployed API at its full gateway context, sending the bearer token in a CUSTOM authorization
     * header instead of the standard {@code Authorization} one, retrying until the expected status. Used by the
     * custom-auth-header feature, whose container sets {@code [apim.oauth_config] auth_header} so the gateway
     * reads the token from that header.
     */
    @When("I invoke the API at gateway context {string} with method {string} using access token {string} in header {string} and payload {string} until response status code becomes {int} within {int} seconds")
    public void invokeApiByContextInHeaderUntilStatus(String context, String httpMethod, String accessToken,
                                                      String headerName, String payload, int expectedStatus,
                                                      int timeoutSeconds) throws Exception {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        invokeUntilStatus(resolvedContext, accessToken, expectedStatus, timeoutSeconds,
                () -> invokeApiByContext(resolvedContext, httpMethod, accessToken, payload, headerName));
    }

    /**
     * Invokes a deployed API at its full gateway context with an extra CUSTOM request header (name + value)
     * alongside the bearer token, retrying until the expected status. Needed by the gateway schema-validation
     * test, where a resource declares a REQUIRED request header (X-Request-ID): omitting it is rejected by the
     * gateway's request schema validation (400), while sending it lets the call through (200). Distinct from the
     * {@code in header} variant, which places the TOKEN in a custom header rather than adding an arbitrary one.
     *
     * <p>{@code {{contextKey}}} placeholders in the header VALUE are resolved, so the value can be something a
     * previous step computed — e.g. the base64 certificate sent in {@code X-WSO2-CLIENT-CERTIFICATE} to prove that
     * header cannot substitute for a real mutual-SSL handshake. A literal without {@code {{}}} passes through
     * unchanged.
     */
    @When("I invoke the API at gateway context {string} with method {string} using access token {string} and payload {string} with request header {string} set to {string} until response status code becomes {int} within {int} seconds")
    public void invokeApiByContextWithHeaderUntilStatus(String context, String httpMethod, String accessToken,
                                                        String payload, String headerName, String headerValue,
                                                        int expectedStatus, int timeoutSeconds) throws Exception {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        String resolvedHeaderValue = Utils.resolveContextPlaceholders(headerValue);
        invokeUntilStatus(resolvedContext, accessToken, expectedStatus, timeoutSeconds, () -> {
            String actualAccessToken = TestContext.resolve(accessToken).toString();
            String actualPayload = (payload == null || payload.isEmpty())
                    ? null : TestContext.resolve(payload).toString();
            String endpointUrl = Utils.getBaseGatewayUrl()
                    + (resolvedContext.startsWith("/") ? "" : "/") + resolvedContext;
            Map<String, String> headers = new HashMap<>();
            headers.put("Authorization", "Bearer " + actualAccessToken);
            headers.put(headerName, resolvedHeaderValue);
            return execute(CurlOption.HttpMethod.valueOf(httpMethod.toUpperCase()), endpointUrl, headers,
                    actualPayload);
        });
    }

    /**
     * Sends exactly one authenticated request with an additional header and publishes its response for the ordinary
     * status/body assertions. This is intentionally not a retrying invocation: callers use it when the legacy
     * contract requires the first completed response to have a particular status (for example, an active token must
     * work before the test revokes it).
     */
    @When("I invoke the API once at gateway context {string} with method {string} using access token {string} and payload {string} with request header {string} set to {string}")
    public void invokeApiByContextOnceWithHeader(String context, String httpMethod, String accessToken, String payload,
                                                 String headerName, String headerValue) throws Exception {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        String actualAccessToken = TestContext.resolve(accessToken).toString();
        String resolvedHeaderValue = Utils.resolveContextPlaceholders(headerValue);
        String actualPayload = payload == null || payload.isEmpty() ? null : TestContext.resolve(payload).toString();
        String endpointUrl = Utils.getBaseGatewayUrl()
                + (resolvedContext.startsWith("/") ? "" : "/") + resolvedContext;
        Map<String, String> headers = new HashMap<>();
        headers.put("Authorization", "Bearer " + actualAccessToken);
        headers.put(headerName, resolvedHeaderValue);
        execute(CurlOption.HttpMethod.valueOf(httpMethod.toUpperCase()), endpointUrl, headers, actualPayload);
    }

    /**
     * Combines the {@code in header} and {@code with request header} variants: the bearer token goes in the given
     * CUSTOM authorization header (the container's {@code [apim.oauth_config] auth_header}) and one additional
     * request header is sent alongside it, retrying until the expected status. No standard {@code Authorization}
     * header is sent.
     */
    @When("I invoke the API at gateway context {string} with method {string} using access token {string} in header {string} and payload {string} with request header {string} set to {string} until response status code becomes {int} within {int} seconds")
    public void invokeApiByContextInHeaderWithHeaderUntilStatus(String context, String httpMethod, String accessToken,
                                                                String tokenHeaderName, String payload,
                                                                String headerName, String headerValue,
                                                                int expectedStatus, int timeoutSeconds)
            throws Exception {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        invokeUntilStatus(resolvedContext, accessToken, expectedStatus, timeoutSeconds,
                () -> invokeApiByContextInHeaderWithHeader(resolvedContext, httpMethod, accessToken, tokenHeaderName,
                        payload, headerName, headerValue));
    }

    /**
     * Single-request form of the custom-token-header plus additional-header invocation; publishes the response for
     * the ordinary status/body assertions without retrying.
     */
    @When("I invoke the API once at gateway context {string} with method {string} using access token {string} in header {string} and payload {string} with request header {string} set to {string}")
    public void invokeApiByContextOnceInHeaderWithHeader(String context, String httpMethod, String accessToken,
                                                         String tokenHeaderName, String payload, String headerName,
                                                         String headerValue) throws Exception {

        invokeApiByContextInHeaderWithHeader(Utils.resolveContextPlaceholders(context), httpMethod, accessToken,
                tokenHeaderName, payload, headerName, headerValue);
    }

    private HttpResponse invokeApiByContextInHeaderWithHeader(String resolvedContext, String httpMethod,
                                                              String accessToken, String tokenHeaderName,
                                                              String payload, String headerName, String headerValue)
            throws IOException {

        String actualAccessToken = TestContext.resolve(accessToken).toString();
        String resolvedHeaderValue = Utils.resolveContextPlaceholders(headerValue);
        String actualPayload = payload == null || payload.isEmpty() ? null : TestContext.resolve(payload).toString();
        String endpointUrl = Utils.getBaseGatewayUrl()
                + (resolvedContext.startsWith("/") ? "" : "/") + resolvedContext;
        Map<String, String> headers = new HashMap<>();
        headers.put(tokenHeaderName, "Bearer " + actualAccessToken);
        headers.put(headerName, resolvedHeaderValue);
        return execute(CurlOption.HttpMethod.valueOf(httpMethod.toUpperCase()), endpointUrl, headers, actualPayload);
    }

    /**
     * Polls the legacy JWT-revocation contract: an invocation may remain successful (200) while the revoke event
     * propagates, and eventually must be rejected (401). Any other completed status is a failure, matching the
     * legacy test's explicit handling of unexpected responses instead of silently retrying them until a later 401.
     */
    @When("I invoke the API at gateway context {string} with method {string} using access token {string} and payload {string} with request header {string} set to {string} until the revoked token is rejected within {int} seconds")
    public void invokeApiUntilRevokedTokenRejected(String context, String httpMethod, String accessToken,
                                                   String payload, String headerName, String headerValue,
                                                   int timeoutSeconds) throws Exception {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        String resolvedHeaderValue = Utils.resolveContextPlaceholders(headerValue);
        // This is a legacy-specific convergence bound, not the framework's general APIM propagation wait. Use the
        // no-floor poll so a 19-second contract cannot silently become the shared 180-second timeout.
        HttpResponse last = Utils.retryUntilWithInterval(timeoutSeconds * 1000L, 1000L, () -> {
            String actualAccessToken = TestContext.resolve(accessToken).toString();
            String actualPayload = (payload == null || payload.isEmpty())
                    ? null : TestContext.resolve(payload).toString();
            String endpointUrl = Utils.getBaseGatewayUrl()
                    + (resolvedContext.startsWith("/") ? "" : "/") + resolvedContext;
            Map<String, String> headers = new HashMap<>();
            headers.put("Authorization", "Bearer " + actualAccessToken);
            headers.put(headerName, resolvedHeaderValue);
            HttpResponse response = execute(CurlOption.HttpMethod.valueOf(httpMethod.toUpperCase()), endpointUrl,
                    headers, actualPayload);
            int status = response.getResponseCode();
            Assert.assertTrue(status == 200 || status == 401,
                    "Unexpected invocation status while waiting for revoked JWT to be rejected: " + status
                            + "; body=" + response.getData());
            return response;
        }, response -> response.getResponseCode() == 401);
        assertReachedExpectedStatus(last, 401);
    }

    /**
     * Invokes a deployed API at its full gateway context sending the body with an EXPLICIT Content-Type (rather
     * than the default application/json), retrying until the expected status. Needed to drive the gateway's
     * message builder for a given content type — e.g. POSTing a malformed XML body as {@code application/xml}
     * so the gateway attempts to build the message and returns a clean error rather than crashing
     * (MalformedRequestTest). The content type is applied to the request entity, so the backend/gateway sees the
     * declared type.
     */
    @When("I invoke the API at gateway context {string} with method {string} using access token {string} and payload {string} with content type {string} until response status code becomes {int} within {int} seconds")
    public void invokeApiByContextWithContentTypeUntilStatus(String context, String httpMethod, String accessToken,
                                                             String payload, String contentType, int expectedStatus,
                                                             int timeoutSeconds) throws Exception {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        invokeUntilStatus(resolvedContext, accessToken, expectedStatus, timeoutSeconds, () -> {
            String actualAccessToken = TestContext.resolve(accessToken).toString();
            String actualPayload = (payload == null || payload.isEmpty())
                    ? "" : TestContext.resolve(payload).toString();
            String endpointUrl = Utils.getBaseGatewayUrl()
                    + (resolvedContext.startsWith("/") ? "" : "/") + resolvedContext;
            Map<String, String> headers = new HashMap<>();
            headers.put("Authorization", "Bearer " + actualAccessToken);
            return execute(CurlOption.HttpMethod.valueOf(httpMethod.toUpperCase()), endpointUrl, headers,
                    actualPayload, contentType);
        });
    }

    /**
     * As {@link #invokeApiByContextWithContentTypeUntilStatus}, but with SEVERAL extra request headers rather
     * than one. Needed by the Moesif analytics header-redaction scenarios, which must present a whole set of
     * headers in a SINGLE call — credential headers the gateway strips unconditionally
     * ({@code Authorization}, {@code apikey}, {@code Cookie}), a header the operator masks by configuration
     * ({@code X-Custom-Auth}), and a benign one that must survive — because the assertion is about which of
     * them appear in the ONE analytics event that call produces. Chaining the existing single-header variant
     * cannot express that: each invocation is its own event.
     *
     * <p>Headers are given as a comma-separated {@code name=value} list, the same shape the block parameter
     * {@code serverFilesToCopy} uses for its pairs. A malformed entry fails loudly rather than being skipped,
     * so a typo cannot quietly turn a redaction assertion into a vacuous one. {@code {{contextKey}}}
     * placeholders are resolved in the values, so a scenario can send something a previous step computed (its
     * unique trace id, an access token). An entry may deliberately override {@code Authorization} — that is
     * how the fault-path scenario presents a garbage credential.
     */
    @When("I invoke the API at gateway context {string} with method {string} using access token {string} and payload {string} with content type {string} and request headers {string} until response status code becomes {int} within {int} seconds")
    public void invokeApiByContextWithHeadersUntilStatus(String context, String httpMethod, String accessToken,
                                                         String payload, String contentType, String headerList,
                                                         int expectedStatus, int timeoutSeconds) throws Exception {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        Map<String, String> extraHeaders = parseHeaderList(headerList);
        invokeUntilStatus(resolvedContext, accessToken, expectedStatus, timeoutSeconds, () -> {
            String actualAccessToken = TestContext.resolve(accessToken).toString();
            String actualPayload = (payload == null || payload.isEmpty())
                    ? "" : TestContext.resolve(payload).toString();
            String endpointUrl = Utils.getBaseGatewayUrl()
                    + (resolvedContext.startsWith("/") ? "" : "/") + resolvedContext;
            Map<String, String> headers = new HashMap<>();
            headers.put("Authorization", "Bearer " + actualAccessToken);
            // Applied AFTER the bearer token so a scenario can deliberately replace it.
            headers.putAll(extraHeaders);
            return execute(CurlOption.HttpMethod.valueOf(httpMethod.toUpperCase()), endpointUrl, headers,
                    actualPayload, contentType);
        });
    }

    /**
     * Parses a {@code name=value,name=value} header list, resolving {@code {{contextKey}}} placeholders in each
     * value. Preserves the given header-name CASING — several analytics assertions turn on the gateway matching
     * a credential header case-insensitively, so a lowercase {@code apikey} must reach the wire as written.
     * Only the first {@code =} splits, so a value may itself contain one.
     */
    private static Map<String, String> parseHeaderList(String headerList) {

        Map<String, String> headers = new HashMap<>();
        if (headerList == null || headerList.isBlank()) {
            return headers;
        }
        for (String entry : headerList.split(",")) {
            String pair = entry.trim();
            if (pair.isEmpty()) {
                continue;
            }
            int split = pair.indexOf('=');
            if (split <= 0 || split == pair.length() - 1) {
                throw new IllegalArgumentException("Malformed request-header entry '" + pair
                        + "' — expected <name>=<value> in a comma-separated list");
            }
            headers.put(pair.substring(0, split).trim(),
                    Utils.resolveContextPlaceholders(pair.substring(split + 1).trim()));
        }
        return headers;
    }

    /**
     * Invokes a deployed API presenting an API key in a NAMED request header (rather than a bearer token),
     * retrying until the expected status. Used to verify api_key security accepts the key only in the API's
     * configured header (e.g. a custom {@code Custom-ApiKey-Header}) and rejects it in the default {@code ApiKey}.
     */
    @When("I invoke the API at gateway context {string} with method {string} using api key {string} in header {string} until response status code becomes {int} within {int} seconds")
    public void invokeApiByContextUsingKeyInHeaderUntilStatus(String context, String httpMethod, String apiKey,
                                                              String headerName, int expectedStatus,
                                                              int timeoutSeconds) throws Exception {

        invokeCredentialInHeaderUntilStatus(context, httpMethod, apiKey, headerName, expectedStatus, timeoutSeconds);
    }

    /**
     * Invokes a deployed API presenting a credential VERBATIM (no {@code Bearer } prefix, no scheme) in a named
     * request header, retrying until the expected status. This is the CROSS-CREDENTIAL step: it presents a
     * credential of one kind in the header belonging to another kind — an OAuth2 access token in {@code apikey},
     * an internal key in {@code apikey}, an api key in {@code Internal-Key}, and so on — which is exactly the
     * confusion the gateway must refuse. It shares the api-key-in-header implementation (same wire shape: an
     * opaque credential string in an arbitrary header); the separate phrasing exists so a feature line states
     * WHICH credential kind is being misused rather than calling an OAuth token an "api key".
     *
     * <p>The expected status is stated per case by the caller and is NOT assumed uniform: these negatives differ
     * by which authenticator claims the request (see CLAUDE.md §12) and each scenario pins its own exact value.
     */
    @When("I invoke the API at gateway context {string} with method {string} presenting credential {string} verbatim in header {string} until response status code becomes {int} within {int} seconds")
    public void invokeApiByContextWithVerbatimCredentialUntilStatus(String context, String httpMethod,
                                                                    String credential, String headerName,
                                                                    int expectedStatus, int timeoutSeconds)
            throws Exception {

        invokeCredentialInHeaderUntilStatus(context, httpMethod, credential, headerName, expectedStatus,
                timeoutSeconds);
    }

    /** Shared retry-until-status loop placing a credential verbatim in a named request header. */
    private void invokeCredentialInHeaderUntilStatus(String context, String httpMethod, String credentialKey,
                                                     String headerName, int expectedStatus, int timeoutSeconds)
            throws Exception {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        invokeUntilStatus(resolvedContext, credentialKey, expectedStatus, timeoutSeconds, () -> {
            String actualCredential = TestContext.resolve(credentialKey).toString();
            String endpointUrl = Utils.getBaseGatewayUrl()
                    + (resolvedContext.startsWith("/") ? "" : "/") + resolvedContext;
            Map<String, String> headers = new HashMap<>();
            headers.put("accept", "application/json");
            headers.put(headerName, actualCredential);
            return execute(CurlOption.HttpMethod.valueOf(httpMethod.toUpperCase()), endpointUrl, headers, "");
        });
    }

    /**
     * Invokes a deployed API by its full gateway context, retrying until the response is a 200 whose body
     * CONTAINS the given marker (or the deadline elapses). Used where two responses share a status code and
     * only the body distinguishes them — e.g. default-version routing, where a versionless context returns 200
     * from whichever version is default and the body reveals which backend served it. The last response is left
     * in context, so a following {@code The response should contain} can re-assert it.
     */
    @When("I invoke the API at gateway context {string} with method {string} using access token {string} and payload {string} until response body contains {string} within {int} seconds")
    public void invokeApiByContextUntilBodyContains(String context, String httpMethod, String accessToken,
                                                    String payload, String expectedBody, int timeoutSeconds)
            throws Exception {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        String marker = Utils.resolveContextPlaceholders(expectedBody);
        long started = System.currentTimeMillis();
        // Accept on body content, not just status — so this one keeps its own accept condition and assertions
        // rather than going through invokeUntilStatus.
        HttpResponse last = Utils.retryUntil(timeoutSeconds * 1000L,
                () -> invokeApiByContext(resolvedContext, httpMethod, accessToken, payload),
                response -> response.getResponseCode() == 200 && response.getData() != null
                        && response.getData().contains(marker));
        Requests.publishPollResult(last);
        if (last != null && last.getResponseCode() == 401) {
            Utils.logAuthRejection(resolvedContext, accessToken, credentialForDiagnostic(accessToken),
                    last.getResponseCode(), last.getData(), System.currentTimeMillis() - started);
        }
        assertReachedExpectedStatus(last, 200);
        String body = last.getData();
        Assert.assertTrue(body != null && body.contains(marker),
                "Response body was missing/null or never contained '" + marker + "' within the deadline; last response: "
                        + body);
    }

    /**
     * The negative counterpart of the variant above: retries until the response is a 200 whose body NO LONGER
     * contains the marker. Needed wherever a policy/config is REMOVED and the effect must disappear — there the
     * status is 200 both before and after, so an until-status-200 poll is satisfied by the still-live old
     * sequence and the absence assertion reads the pre-change response (a real CI failure at
     * mediation_policies.feature:374). Management-plane deployment status cannot substitute: it flips when the
     * revision row is written, which is not when synapse has hot-swapped. Polling the data plane for the absence
     * is the only gate that distinguishes the two states.
     */
    @When("I invoke the API at gateway context {string} with method {string} using access token {string} and payload {string} until response body no longer contains {string} within {int} seconds")
    public void invokeApiByContextUntilBodyNoLongerContains(String context, String httpMethod, String accessToken,
                                                            String payload, String absentBody, int timeoutSeconds)
            throws Exception {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        String marker = Utils.resolveContextPlaceholders(absentBody);
        long started = System.currentTimeMillis();
        HttpResponse last = Utils.retryUntil(timeoutSeconds * 1000L,
                () -> invokeApiByContext(resolvedContext, httpMethod, accessToken, payload),
                response -> response.getResponseCode() == 200 && response.getData() != null
                        && !response.getData().contains(marker));
        Requests.publishPollResult(last);
        if (last != null && last.getResponseCode() == 401) {
            Utils.logAuthRejection(resolvedContext, accessToken, credentialForDiagnostic(accessToken),
                    last.getResponseCode(), last.getData(), System.currentTimeMillis() - started);
        }
        assertReachedExpectedStatus(last, 200);
        String body = last.getData();
        Assert.assertFalse(body == null || body.contains(marker),
                "Response body was null or still contained '" + marker + "' when the deadline elapsed, so the "
                        + "change never reached the gateway; last response: " + body);
    }

    /**
     * Invokes a deployed API at its full gateway context with an EXPLICIT Content-Type, retrying until the
     * response is a 200 whose body CONTAINS the given marker. The combination the two single-axis variants
     * cannot express: a RESPONSE-flow transformation policy is only exercised when the request carries the
     * right content type, and its effect shows up in the BODY while the status stays 200 throughout — so a
     * status-based retry cannot wait for a redeployed policy to take effect.
     */
    @When("I invoke the API at gateway context {string} with method {string} using access token {string} and payload {string} with content type {string} until response body contains {string} within {int} seconds")
    public void invokeApiByContextWithContentTypeUntilBodyContains(String context, String httpMethod,
                                                                   String accessToken, String payload,
                                                                   String contentType, String expectedBody,
                                                                   int timeoutSeconds) throws Exception {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        String marker = Utils.resolveContextPlaceholders(expectedBody);
        long started = System.currentTimeMillis();
        HttpResponse last = Utils.retryUntil(timeoutSeconds * 1000L, () -> {
            String actualAccessToken = TestContext.resolve(accessToken).toString();
            String actualPayload = (payload == null || payload.isEmpty())
                    ? "" : TestContext.resolve(payload).toString();
            String endpointUrl = Utils.getBaseGatewayUrl()
                    + (resolvedContext.startsWith("/") ? "" : "/") + resolvedContext;
            Map<String, String> headers = new HashMap<>();
            headers.put("Authorization", "Bearer " + actualAccessToken);
            return execute(CurlOption.HttpMethod.valueOf(httpMethod.toUpperCase()), endpointUrl, headers,
                    actualPayload, contentType);
        }, response -> response.getResponseCode() == 200 && response.getData() != null
                && response.getData().contains(marker));
        Requests.publishPollResult(last);
        if (last != null && last.getResponseCode() == 401) {
            Utils.logAuthRejection(resolvedContext, accessToken, credentialForDiagnostic(accessToken),
                    last.getResponseCode(), last.getData(), System.currentTimeMillis() - started);
        }
        assertReachedExpectedStatus(last, 200);
        String body = last.getData();
        Assert.assertTrue(body != null && body.contains(marker),
                "Response body was missing/null or never contained '" + marker + "' within the deadline; last response: "
                        + body);
    }

    /**
     * Response-transformation variant for a scenario that changes a member API and redeploys an existing product.
     * The ordinary body-marker step deliberately has no side effects: it is an assertion-target poll. This
     * explicit variant is for the propagation-sensitive flow where a lost product deployment event leaves the
     * gateway returning a valid 200 with the old body. It re-fires deployment once only after that distinguishing
     * stale behavior is observed, then polls the same data-plane marker again.
     */
    @When("I invoke the API at gateway context {string} with method {string} using access token {string} and payload {string} with content type {string} until response body contains {string} within {int} seconds, re-deploying the {string} resource {string} if propagation is lost")
    public void invokeApiByContextWithContentTypeUntilBodyContainsAndRedeploy(String context, String httpMethod,
                                                                                String accessToken, String payload,
                                                                                String contentType, String expectedBody,
                                                                                int timeoutSeconds, String resourceType,
                                                                                String resourceId) throws Exception {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        String marker = Utils.resolveContextPlaceholders(expectedBody);
        long timeoutMillis = timeoutSeconds * 1000L;
        long started = System.currentTimeMillis();
        HttpResponse last = invokeUntilBodyMarker(resolvedContext, httpMethod, accessToken, payload, contentType,
                marker, timeoutMillis);

        // Reconcile only the evidence this step is intended to heal: a valid response whose body is still the
        // pre-change representation. Auth/connectivity/status failures remain ordinary invocation failures.
        boolean staleBehavior = last != null && last.getResponseCode() == 200 && last.getData() != null
                && !last.getData().contains(marker);
        if (staleBehavior) {
            HealGate.Verdict verdict = publisherBaseSteps.reconcileAndRedeployRevision(resourceType,
                    TestContext.resolve(resourceId).toString());
            if (verdict instanceof HealGate.Fatal fatal) {
                Assert.fail("Could not re-deploy " + resourceType + " " + resourceId
                        + " after observing stale gateway behavior: " + fatal.why());
            }
            last = invokeUntilBodyMarker(resolvedContext, httpMethod, accessToken, payload, contentType, marker,
                    timeoutMillis);
        }

        Requests.publishPollResult(last);
        if (last != null && last.getResponseCode() == 401) {
            Utils.logAuthRejection(resolvedContext, accessToken, credentialForDiagnostic(accessToken),
                    last.getResponseCode(), last.getData(), System.currentTimeMillis() - started);
        }
        assertReachedExpectedStatus(last, 200);
        String body = last == null ? null : last.getData();
        Assert.assertTrue(body != null && body.contains(marker),
                "Response body was missing/null or never contained '" + marker + "' after the bounded deployment "
                        + "heal; last response: " + body);
    }

    /** Polls the data plane for the behavior that identifies the newly deployed policy. */
    private HttpResponse invokeUntilBodyMarker(String resolvedContext, String httpMethod, String accessToken,
                                               String payload, String contentType, String marker,
                                               long timeoutMillis) throws Exception {
        return Utils.retryUntil(timeoutMillis, () -> {
            String actualAccessToken = TestContext.resolve(accessToken).toString();
            String actualPayload = (payload == null || payload.isEmpty())
                    ? "" : TestContext.resolve(payload).toString();
            String endpointUrl = Utils.getBaseGatewayUrl()
                    + (resolvedContext.startsWith("/") ? "" : "/") + resolvedContext;
            Map<String, String> headers = new HashMap<>();
            headers.put("Authorization", "Bearer " + actualAccessToken);
            return execute(CurlOption.HttpMethod.valueOf(httpMethod.toUpperCase()), endpointUrl, headers,
                    actualPayload, contentType);
        }, response -> response.getResponseCode() == 200 && response.getData() != null
                && response.getData().contains(marker));
    }

    /** Single invocation addressing the API by its full gateway context path (no tenant prefixing). */
    private HttpResponse invokeApiByContext(String resolvedContext, String httpMethod, String accessToken,
                                            String payload) throws IOException {
        return invokeApiByContext(resolvedContext, httpMethod, accessToken, payload, "Authorization");
    }

    /** As above, but places the bearer token in the given authorization header name. */
    private HttpResponse invokeApiByContext(String resolvedContext, String httpMethod, String accessToken,
                                            String payload, String authHeaderName) throws IOException {
        return invokeApiByContext(resolvedContext, httpMethod, accessToken, payload, authHeaderName,
                Constants.CONTENT_TYPES.APPLICATION_JSON, Map.of());
    }

    /** As above, with an explicit content type and extra request headers sent beside the bearer token. */
    private HttpResponse invokeApiByContext(String resolvedContext, String httpMethod, String accessToken,
                                            String payload, String authHeaderName, String contentType,
                                            Map<String, String> extraHeaders) throws IOException {

        String actualAccessToken = TestContext.resolve(accessToken).toString();
        String actualPayload = (payload == null || payload.isBlank()) ? "" : TestContext.resolve(payload).toString();
        // The context already carries any /t/<tenant> prefix, so append it directly to the gateway base URL.
        String endpointUrl = Utils.getBaseGatewayUrl() + (resolvedContext.startsWith("/") ? "" : "/") + resolvedContext;

        Map<String, String> headers = new HashMap<>();
        headers.put(authHeaderName, "Bearer " + actualAccessToken);
        headers.putAll(extraHeaders);

        return execute(CurlOption.HttpMethod.valueOf(httpMethod.toUpperCase()), endpointUrl, headers, actualPayload,
                contentType);
    }

    /**
     * Invokes an API endpoint using an OAuth2 access token for authentication.
     * Supports GET, POST, PUT, and DELETE HTTP methods. The access token is resolved from the test context
     * and included in the Authorization header as a Bearer token.
     *
     * @param path The API resource path to invoke
     * @param httpMethod The HTTP method to use (GET, POST, PUT, or DELETE)
     * @param accessToken Context key containing the access token to use for authentication
     * @param payload Context key containing the request payload
     */
    @When("I invoke the API resource at path {string} with method {string} using access token {string} and payload {string}")
    public HttpResponse invokeApiUsingAccessToken(String path, String httpMethod, String accessToken, String payload)
            throws IOException {

        String actualAccessToken = TestContext.resolve(accessToken).toString();
        String actualPayload = (payload == null || payload.isBlank()) ? "" : TestContext.resolve(payload).toString();
        // Resolve {{contextKey}} placeholders in the path so the invocation can target a uniquely-generated
        // API context (names/contexts are randomized by ${UNIQUE:...}), e.g. "{{apiContext}}/1.0.0/...".
        String resolvedPath = Utils.resolveContextPlaceholders(path);
        String endpointUrl = Utils.getAPIInvocationURL(Utils.getBaseGatewayUrl(), resolvedPath, Identity.actingTenantDomain());

        Map<String, String> headers = new HashMap<>();
        headers.put("Authorization", "Bearer " + actualAccessToken);

        return execute(CurlOption.HttpMethod.valueOf(httpMethod.toUpperCase()), endpointUrl, headers, actualPayload);
    }

    /**
     * Invokes an API endpoint using an API Key for authentication.
     * Supports GET, POST, PUT, and DELETE HTTP methods. The API key is resolved from the test context
     * and included in the ApiKey header.
     *
     * @param path The API resource path to invoke
     * @param httpMethod The HTTP method to use (GET, POST, PUT, or DELETE)
     * @param apikey Context key containing the API key to use for authentication
     */
    @When("I invoke the API resource at path {string} with method {string} using api key {string}")
    public HttpResponse invokeApiUsingKey(String path, String httpMethod, String apikey) throws IOException {

        String endpointUrl = Utils.getAPIInvocationURL(Utils.getBaseGatewayUrl(),
                Utils.resolveContextPlaceholders(path), Identity.actingTenantDomain());
        return invokeWithApiKey(endpointUrl, httpMethod, apikey);
    }

    /**
     * Invokes an API using an API key, addressing it by its full gateway context path (the {@code context}
     * field returned by the Publisher API, which already carries the {@code /t/<tenant>} prefix for tenant
     * APIs) — so no tenant prefix is added here. Use this for the tenant rows of a Scenario Outline; the
     * {@code at path} variant double-prefixes a tenant context.
     */
    @When("I invoke the API at gateway context {string} with method {string} using api key {string} until response status code becomes {int} within {int} seconds")
    public void invokeApiByContextUsingKeyUntilStatus(String context, String httpMethod, String apikey,
                                                      int expectedStatus, int timeoutSeconds) throws Exception {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        String endpointUrl = Utils.getBaseGatewayUrl() + (resolvedContext.startsWith("/") ? "" : "/") + resolvedContext;
        invokeUntilStatus(resolvedContext, apikey, expectedStatus, timeoutSeconds,
                () -> invokeWithApiKey(endpointUrl, httpMethod, apikey));
    }

    /**
     * API-key invocation with a request PAYLOAD (e.g. an AI API's {@code POST /chat/completions}), retrying
     * until the expected status. The api-key {@code ApiKey} header carries auth; the payload is sent as the
     * body. Needed because the no-payload api-key variant can't drive POST bodies.
     */
    @When("I invoke the API at gateway context {string} with method {string} using api key {string} and payload {string} until response status code becomes {int} within {int} seconds")
    public void invokeApiByContextUsingKeyAndPayloadUntilStatus(String context, String httpMethod, String apikey,
                                                                String payload, int expectedStatus,
                                                                int timeoutSeconds) throws Exception {
        String resolvedContext = Utils.resolveContextPlaceholders(context);
        String endpointUrl = Utils.getBaseGatewayUrl() + (resolvedContext.startsWith("/") ? "" : "/") + resolvedContext;
        invokeUntilStatus(resolvedContext, apikey, expectedStatus, timeoutSeconds, () -> {
            String actualKey = TestContext.resolve(apikey).toString();
            String actualPayload = (payload == null || payload.isEmpty())
                    ? "" : TestContext.resolve(payload).toString();
            Map<String, String> headers = new HashMap<>();
            headers.put("accept", "application/json");
            headers.put("ApiKey", actualKey);
            return execute(CurlOption.HttpMethod.valueOf(httpMethod.toUpperCase()), endpointUrl, headers,
                    actualPayload);
        });
    }

    /** HTTP-listener counterpart for API-key invocations whose legacy contract explicitly used non-TLS gateway. */
    @When("I invoke the API at HTTP gateway context {string} with method {string} using api key {string} and payload {string} until response status code becomes {int} within {int} seconds")
    public void invokeApiByHttpContextUsingKeyAndPayloadUntilStatus(String context, String httpMethod, String apiKey,
                                                                    String payload, int expectedStatus,
                                                                    int timeoutSeconds) throws Exception {
        String resolvedContext = Utils.resolveContextPlaceholders(context);
        String endpointUrl = Utils.getBaseGatewayHttpUrl()
                + (resolvedContext.startsWith("/") ? "" : "/") + resolvedContext;
        invokeUntilStatus(endpointUrl, apiKey, expectedStatus, timeoutSeconds, () -> {
            String actualKey = TestContext.resolve(apiKey).toString();
            String actualPayload = (payload == null || payload.isEmpty())
                    ? "" : TestContext.resolve(payload).toString();
            Map<String, String> headers = new HashMap<>();
            headers.put("accept", "application/json");
            headers.put("ApiKey", actualKey);
            return execute(CurlOption.HttpMethod.valueOf(httpMethod.toUpperCase()), endpointUrl, headers,
                    actualPayload, Constants.CONTENT_TYPES.APPLICATION_JSON);
        });
    }

    /**
     * API-key invocation presenting an {@code X-Forwarded-For} header, retrying until the expected status. For an
     * API key generated with a {@code permittedIP} restriction, the REST passthrough derives the client IP from
     * {@code X-Forwarded-For}, so a matching XFF is authorised (200) and a non-matching one is rejected (403).
     * (Verified on a standalone server.)
     */
    @When("I invoke the API at gateway context {string} with method {string} using api key {string} and forwarded-for {string} until response status code becomes {int} within {int} seconds")
    public void invokeApiByContextUsingKeyAndXffUntilStatus(String context, String httpMethod, String apikey,
                                                            String forwardedFor, int expectedStatus,
                                                            int timeoutSeconds) throws Exception {
        String resolvedContext = Utils.resolveContextPlaceholders(context);
        String endpointUrl = Utils.getBaseGatewayUrl() + (resolvedContext.startsWith("/") ? "" : "/") + resolvedContext;
        invokeUntilStatus(resolvedContext, apikey, expectedStatus, timeoutSeconds, () -> {
            Map<String, String> headers = new HashMap<>();
            headers.put("accept", "application/json");
            headers.put("ApiKey", TestContext.resolve(apikey).toString());
            headers.put("X-Forwarded-For", Utils.resolveContextPlaceholders(forwardedFor));
            return execute(CurlOption.HttpMethod.valueOf(httpMethod.toUpperCase()), endpointUrl, headers, "");
        });
    }

    /**
     * API-key invocation presenting a {@code Referer} header, retrying until the expected status. For a key
     * generated with a {@code permittedReferer} restriction, the gateway matches the request's {@code Referer}
     * against the permitted patterns — a matching Referer is authorised (200), a non-matching one is forbidden
     * (403). Ports the REST api-key Referer-restriction case of APISecurityTestCase.
     */
    @When("I invoke the API at gateway context {string} with method {string} using api key {string} and referer {string} until response status code becomes {int} within {int} seconds")
    public void invokeApiByContextUsingKeyAndRefererUntilStatus(String context, String httpMethod, String apikey,
                                                                String referer, int expectedStatus,
                                                                int timeoutSeconds) throws Exception {
        String resolvedContext = Utils.resolveContextPlaceholders(context);
        String endpointUrl = Utils.getBaseGatewayUrl() + (resolvedContext.startsWith("/") ? "" : "/") + resolvedContext;
        invokeUntilStatus(resolvedContext, apikey, expectedStatus, timeoutSeconds, () -> {
            Map<String, String> headers = new HashMap<>();
            headers.put("accept", "application/json");
            headers.put("ApiKey", TestContext.resolve(apikey).toString());
            headers.put("Referer", Utils.resolveContextPlaceholders(referer));
            return execute(CurlOption.HttpMethod.valueOf(httpMethod.toUpperCase()), endpointUrl, headers, "");
        });
    }

    /**
     * Basic-auth invocation using an ACTOR's carbon credentials (username:password → {@code Authorization: Basic}),
     * retrying until the expected status. For an API whose securityScheme includes {@code basic_auth}, valid user
     * credentials are authorised (200). Ports the basic-auth positive of APISecurityTestCase.
     */
    @When("I invoke the API at gateway context {string} with method {string} using basic auth for actor {string} until response status code becomes {int} within {int} seconds")
    public void invokeApiByContextUsingBasicAuthActor(String context, String httpMethod, String actorRef,
                                                      int expectedStatus, int timeoutSeconds) throws Exception {
        User actor = Identity.resolveActor(actorRef);
        String creds = Base64.getEncoder().encodeToString(
                (actor.getUserName() + ":" + actor.getPassword()).getBytes(StandardCharsets.UTF_8));
        invokeWithBasicAuthUntilStatus(context, httpMethod, "Basic " + creds, expectedStatus, timeoutSeconds);
    }

    /**
     * Basic-auth invocation with EXPLICIT username/password (for the wrong-credentials negative), retrying until
     * the expected status. Wrong credentials are rejected (401).
     */
    @When("I invoke the API at gateway context {string} with method {string} using basic auth username {string} password {string} until response status code becomes {int} within {int} seconds")
    public void invokeApiByContextUsingBasicAuthCreds(String context, String httpMethod, String username,
                                                      String password, int expectedStatus, int timeoutSeconds)
            throws Exception {
        String creds = Base64.getEncoder().encodeToString(
                (Utils.resolveContextPlaceholders(username) + ":" + Utils.resolveContextPlaceholders(password))
                        .getBytes(StandardCharsets.UTF_8));
        invokeWithBasicAuthUntilStatus(context, httpMethod, "Basic " + creds, expectedStatus, timeoutSeconds);
    }

    /**
     * Basic-auth invocation whose expected outcome is explicitly mode-dependent. Email-shaped usernames are
     * parsed differently when email-domain support is enabled, so the same email credential must be accepted in
     * email-user mode and rejected in ordinary username mode rather than making either block skip the scenario.
     */
    @When("I invoke the API at gateway context {string} with method {string} using basic auth username {string} password {string} until response status code becomes {int} when email username mode is disabled or {int} when enabled within {int} seconds")
    public void invokeApiByContextUsingBasicAuthCredsForUsernameMode(String context, String httpMethod,
            String username, String password, int standardModeStatus, int emailModeStatus, int timeoutSeconds)
            throws Exception {
        String creds = Base64.getEncoder().encodeToString(
                (Utils.resolveContextPlaceholders(username) + ":" + Utils.resolveContextPlaceholders(password))
                        .getBytes(StandardCharsets.UTF_8));
        Object emailUserMode = TestContext.get(TenantUserProvisioner.EMAIL_USER_MODE_KEY);
        Assert.assertTrue(emailUserMode instanceof Boolean,
                "Block did not publish the emailUserMode setting; cannot select the expected Basic-auth result");
        int expectedStatus = (Boolean) emailUserMode ? emailModeStatus : standardModeStatus;
        invokeWithBasicAuthUntilStatus(context, httpMethod, "Basic " + creds, expectedStatus, timeoutSeconds);
    }

    /**
     * Basic-auth invocation using a VALID actor's username with an OVERRIDDEN (wrong) password — the faithful
     * wrong-credentials negative (a valid user + bad password → 401, consistently across tenants; a made-up
     * domainless username instead resolves against the super tenant and yields 403 on a tenant API).
     */
    @When("I invoke the API at gateway context {string} with method {string} using basic auth for actor {string} with password {string} until response status code becomes {int} within {int} seconds")
    public void invokeApiByContextUsingBasicAuthActorPassword(String context, String httpMethod, String actorRef,
                                                              String password, int expectedStatus, int timeoutSeconds)
            throws Exception {
        User actor = Identity.resolveActor(actorRef);
        String creds = Base64.getEncoder().encodeToString(
                (actor.getUserName() + ":" + Utils.resolveContextPlaceholders(password)).getBytes(StandardCharsets.UTF_8));
        invokeWithBasicAuthUntilStatus(context, httpMethod, "Basic " + creds, expectedStatus, timeoutSeconds);
    }

    /** Shared retry-until-status loop for a fixed {@code Authorization} header (Basic-auth invocations). */
    private void invokeWithBasicAuthUntilStatus(String context, String httpMethod, String authHeader,
                                                int expectedStatus, int timeoutSeconds) throws Exception {
        String resolvedContext = Utils.resolveContextPlaceholders(context);
        String endpointUrl = Utils.getBaseGatewayUrl() + (resolvedContext.startsWith("/") ? "" : "/") + resolvedContext;
        // No credential context key: basic-auth credentials are built inline, and are not a JWT whose jti could
        // be correlated against the gateway's revocation/invalid-token caches.
        invokeUntilStatus(resolvedContext, null, expectedStatus, timeoutSeconds, () -> {
            Map<String, String> headers = new HashMap<>();
            headers.put("accept", "application/json");
            headers.put("Authorization", authHeader);
            return execute(CurlOption.HttpMethod.valueOf(httpMethod.toUpperCase()), endpointUrl, headers, "");
        });
    }

    /** Single API-key invocation against a fully-built gateway URL. */
    private HttpResponse invokeWithApiKey(String endpointUrl, String httpMethod, String apikey) throws IOException {

        String actualKey = TestContext.resolve(apikey).toString();
        Map<String, String> headers = new HashMap<>();
        headers.put("accept", "application/json");
        headers.put("ApiKey", actualKey);

        return execute(CurlOption.HttpMethod.valueOf(httpMethod.toUpperCase()), endpointUrl, headers, "");
    }

    /**
     * Invokes a deployed API by its full gateway context using a publisher **internal API key** (the
     * {@code Internal-Key} header), retrying until the expected status. Unlike a devportal application API key
     * or a subscription token, the internal key can invoke a deployed-but-unpublished (CREATED-stage) API — the
     * publisher try-out path. Addresses the API by context verbatim (no tenant prefixing).
     */
    @When("I invoke the API at gateway context {string} with method {string} using internal key {string} until response status code becomes {int} within {int} seconds")
    public void invokeApiByContextUsingInternalKeyUntilStatus(String context, String httpMethod, String internalKey,
                                                              int expectedStatus, int timeoutSeconds) throws Exception {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        String endpointUrl = Utils.getBaseGatewayUrl() + (resolvedContext.startsWith("/") ? "" : "/") + resolvedContext;
        invokeUntilStatus(resolvedContext, internalKey, expectedStatus, timeoutSeconds,
                () -> invokeWithInternalKey(endpointUrl, httpMethod, internalKey));
    }

    /** Single internal-key invocation against a fully-built gateway URL (token in the {@code Internal-Key} header). */
    private HttpResponse invokeWithInternalKey(String endpointUrl, String httpMethod, String internalKey) throws IOException {

        String actualKey = TestContext.resolve(internalKey).toString();
        Map<String, String> headers = new HashMap<>();
        headers.put("accept", "*/*");
        headers.put("Internal-Key", actualKey);

        return execute(CurlOption.HttpMethod.valueOf(httpMethod.toUpperCase()), endpointUrl, headers, "");
    }

    /**
     * Invokes an API using an API Key, retrying until the response reaches the expected status code or
     * the timeout elapses. Useful right after deployment/publish while the gateway eventually becomes
     * consistent. The last response is left in context for the following assertion step.
     *
     * @param path           The API resource path to invoke
     * @param httpMethod     The HTTP method to use
     * @param apikey         Context key containing the API key
     * @param expectedStatus The response status code to wait for
     * @param timeoutSeconds Maximum time to keep retrying, in seconds
     */
    @When("I invoke the API resource at path {string} with method {string} using api key {string} until response status code becomes {int} within {int} seconds")
    public void invokeApiUsingKeyUntilStatus(String path, String httpMethod, String apikey, int expectedStatus,
                                             int timeoutSeconds) throws Exception {

        invokeUntilStatus(Utils.resolveContextPlaceholders(path), apikey, expectedStatus, timeoutSeconds,
                () -> invokeApiUsingKey(path, httpMethod, apikey));
    }

    /**
     * Invokes an API using an access token, retrying until the response reaches the expected status
     * code or the timeout elapses. Useful for eventual-consistency waits (e.g. a token becoming valid
     * after subscription, or invalid after revocation). The last response is left in context.
     *
     * @param path           The API resource path to invoke
     * @param httpMethod     The HTTP method to use
     * @param accessToken    Context key containing the access token
     * @param payload        Context key containing the request payload
     * @param expectedStatus The response status code to wait for
     * @param timeoutSeconds Maximum time to keep retrying, in seconds
     */
    @When("I invoke the API resource at path {string} with method {string} using access token {string} and payload {string} until response status code becomes {int} within {int} seconds")
    public void invokeApiUsingAccessTokenUntilStatus(String path, String httpMethod, String accessToken, String payload,
                                                     int expectedStatus, int timeoutSeconds) throws Exception {

        invokeUntilStatus(Utils.resolveContextPlaceholders(path), accessToken, expectedStatus, timeoutSeconds,
                () -> invokeApiUsingAccessToken(path, httpMethod, accessToken, payload));
    }

    /**
     * Invokes the OpenID Connect userinfo endpoint with the given access token and stores the response.
     *
     * <p>The endpoint is resolved TENANT-AWARE from the acting actor's tenant: a tenant user's token must be
     * presented at {@code t/<tenant>/oauth2/userinfo} (see
     * {@link Utils#getUserInfoEndpointURL(String, String)}). This step previously always built the unprefixed
     * super-tenant path, so the tenant row of the OpenID scenario never actually exercised the tenant path its
     * comment claimed — and presenting a tenant token at the super path intermittently answered 400
     * {@code "Error in getting AccessTokenDO"}, a real flake this resolves.
     *
     * @param accessToken Context key containing the access token
     */
    @When("I invoke the OpenID userinfo endpoint using access token {string}")
    public void invokeUserInfoEndpoint(String accessToken) throws Exception {

        String actualAccessToken = TestContext.resolve(accessToken).toString();
        String baseUrl = TestContext.get("baseUrl").toString();

        Map<String, String> headers = new HashMap<>();
        headers.put("Authorization", "Bearer " + actualAccessToken);
        headers.put("accept", "application/json");

        // Tenant-aware by design: a tenant token must be presented at t/<tenant>/oauth2/userinfo. The acting
        // actor's @domain does NOT re-route the un-prefixed path, so resolving the tenant here is what makes the
        // tenant row of an actor Scenario Outline genuinely exercise the tenant route rather than repeat the
        // super-tenant one (ports the legacy OpenIDTokenAPITestCase tenant branch).
        execute(CurlOption.HttpMethod.GET,
                Utils.getUserInfoEndpointURL(baseUrl, Identity.actingTenantDomain()), headers, null);
    }

    /** Invokes userinfo with an explicit route and optional query, for legacy endpoint-shape parity checks. */
    @When("I invoke the OpenID userinfo endpoint using access token {string} at route {string} with query {string}")
    public void invokeUserInfoEndpoint(String accessToken, String route, String query) throws Exception {

        String actualAccessToken = TestContext.resolve(accessToken).toString();
        String baseUrl = TestContext.get("baseUrl").toString();
        String endpoint;
        if ("unqualified".equals(route)) {
            endpoint = Utils.getUserInfoEndpointURL(baseUrl);
        } else if ("tenant-qualified".equals(route)) {
            endpoint = Utils.getUserInfoEndpointURL(baseUrl, Identity.actingTenantDomain());
        } else {
            throw new IllegalArgumentException("Unsupported userinfo route: " + route);
        }
        if (!query.isBlank() && !"none".equals(query)) {
            endpoint += "?" + query;
        }

        Map<String, String> headers = new HashMap<>();
        headers.put("Authorization", "Bearer " + actualAccessToken);
        headers.put("accept", "application/json");
        execute(CurlOption.HttpMethod.GET, endpoint, headers, null);
    }

    /**
     * Invokes a SOAP API endpoint using an OAuth2 access token for authentication.
     * This step sets the appropriate Content-Type header for SOAP (text/xml) and includes the SOAPAction header
     * if provided. The payload should be a SOAP envelope in XML format.
     *
     * @param path The SOAP API resource path to invoke
     * @param accessToken Context key containing the access token to use for authentication
     * @param payload Context key containing the SOAP request payload (XML format)
     * @param soapAction The SOAPAction header value
     */
    @When("I invoke the SOAP API at path {string} using access token {string} and payload {string} and soap action {string}")
    public void iInvokeTheSOAPAPIAtPathUsingAccessTokenAndPayloadAndSoapAction(String path, String accessToken, String payload, String soapAction) throws IOException {

        String actualAccessToken = TestContext.resolve(accessToken).toString();
        String actualPayload = TestContext.resolve(payload).toString();
        String endpointUrl = Utils.getAPIInvocationURL(Utils.getBaseGatewayUrl(),
                Utils.resolveContextPlaceholders(path), Identity.actingTenantDomain());

        Map<String, String> headers = new HashMap<>();
        headers.put("Authorization", "Bearer " + actualAccessToken);
        headers.put("Content-Type", Constants.CONTENT_TYPES.TEXT_XML);
        if (soapAction != null && !soapAction.isBlank()) {
            headers.put("SOAPAction", soapAction);
        }

        execute(CurlOption.HttpMethod.POST, endpointUrl, headers, actualPayload, Constants.CONTENT_TYPES.TEXT_XML);
    }

    /**
     * Invokes a SOAP API addressing it by its full gateway context path (the {@code context} field returned by
     * the Publisher API, which already carries the {@code /t/<tenant>} prefix for tenant APIs) — so no tenant
     * prefix is added here. Use this when the path was captured from an API's {@code context} (needed for the
     * tenant rows of a Scenario Outline); the {@code at path} variant double-prefixes a tenant context.
     */
    @When("I invoke the SOAP API at gateway context {string} using access token {string} and payload {string} and soap action {string}")
    public void invokeSoapByGatewayContext(String context, String accessToken, String payload, String soapAction) throws IOException {

        String actualAccessToken = TestContext.resolve(accessToken).toString();
        String actualPayload = TestContext.resolve(payload).toString();
        String resolvedContext = Utils.resolveContextPlaceholders(context);
        String endpointUrl = Utils.getBaseGatewayUrl() + (resolvedContext.startsWith("/") ? "" : "/") + resolvedContext;

        Map<String, String> headers = new HashMap<>();
        headers.put("Authorization", "Bearer " + actualAccessToken);
        headers.put("Content-Type", Constants.CONTENT_TYPES.TEXT_XML);
        if (soapAction != null && !soapAction.isBlank()) {
            headers.put("SOAPAction", soapAction);
        }

        execute(CurlOption.HttpMethod.POST, endpointUrl, headers, actualPayload, Constants.CONTENT_TYPES.TEXT_XML);
    }

    /**
     * Invokes a published SSE API through the gateway and counts the events that arrive, addressing it by its full
     * gateway context (which already carries {@code /t/<tenant>} for a tenant API — see the REST context variant).
     *
     * <p>SSE is NOT a WebSocket protocol: {@code SseApiHandler} rewrites the verb to SUBSCRIBE for authentication
     * and the API is otherwise an ordinary synapse resource bound to the default (HTTP passthrough) transport, so
     * this is a plain authenticated GET on the gateway and funnels through {@link #execute} like every other
     * invocation. The stream is BOUNDED by construction — the emitter sends exactly {@code events} frames (the
     * {@code count} query parameter) and then closes — so the client reads it to completion as a normal response
     * body instead of needing a streaming receiver plus a race-prone "how long shall I listen" window. That is
     * what makes the received count exact rather than "whatever arrived before teardown", which the legacy
     * unbounded Jetty {@code EventSourceServlet} could not offer.
     *
     * <p>Events are counted as {@code data:} lines, one per frame (the emitter writes a single data line per
     * event). {@code tag} scopes the emitter's own diagnostic record of this stream so the following backend
     * cross-check reads THIS stream and not a sibling scenario's — pass a unique value.
     */
    @When("I invoke the SSE API at gateway context {string} using access token {string} requesting {int} events tagged {string} within {int} seconds")
    public void invokeSseApiByGatewayContext(String context, String accessToken, int events, String tag,
                                             int timeoutSeconds) throws Exception {
        invokeSse(context, accessToken, events, tag, timeoutSeconds, events, null);
    }

    /**
     * The event-quota arc: opens the stream repeatedly until the plan's quota has been consumed and the gateway
     * delivers ZERO events, which is the one exactly-determined state a streaming quota produces. Ports the
     * event-quota half of ServerSentEventsAPITestCase#testSseApiThrottling.
     *
     * <p>WHY ZERO AND NOT "EXACTLY N". The obvious shape — request 20 events against a 2-events/min plan and assert
     * exactly 2 arrive — is NOT a property of the product, and asserting it would be a guess wearing an exact
     * assertion. {@code SseResponseStreamInterceptor.targetResponse} counts the {@code "\n\n"}-delimited events in
     * each buffer and then does two INDEPENDENT things: it READS the throttle verdict out of the shared throttle-data
     * holder ({@code SseUtils.isThrottled} over the resource-, subscription- and application-level keys) and it
     * PUBLISHES the event count to the traffic manager on a separate executor
     * ({@code SseUtils.publishNonThrottledEvent}). The verdict therefore lags the traffic that caused it by one
     * decision round-trip, so a handful of events past the quota are still forwarded before the holder flips.
     * MEASURED: with a 2-events/min plan and a 1s emitter cadence the gateway delivered 4 of 20 — genuinely
     * truncated, but not at the quota. "Fewer than requested" would be the §12-forbidden widened form (and vacuous
     * at zero, the defect that let legacy ThrottlingTestCase pass with a dead fan-out), so neither shape is used.
     * Once the verdict HAS landed the quota is absolute for the rest of the window, and that end state is exact: a
     * fresh stream yields exactly 0 events. This is also the legacy's own second observable — it reconnected after
     * the throttle and expected the reconnect to be refused.
     *
     * <p>VACUITY IS KILLED BY THE FIRST ATTEMPT, which must deliver at least one event: an API that never routed
     * would answer 0 immediately and otherwise satisfy this step. So the assertion is a pair — the stream worked,
     * then the quota silenced it — and the step fails naming which half did not hold.
     *
     * <p>{@link Utils#retryUntil} and not {@link Utils#awaitSettledCount} (§15): the target is not a monotonic
     * counter converging on a total, it is a per-stream outcome that must reach one specific value. The accept
     * condition here is {@code == 0}, not {@code >= 0}, so the "accept on reached, assert exact" hazard that makes
     * {@code retryUntil} unsound for a final COUNT does not arise — there is no over-count below zero to miss.
     *
     * <p>Per the docs an SSE event is counted server→client ONLY (unlike WebSocket's both-direction aggregate), so
     * no halving applies. The caller attaches the quota as the API's SUBSCRIPTION TIER; an earlier revision used an
     * API-level {@code apiThrottlingPolicy}, which is not a streaming lever at all, so its "20/20 delivered"
     * measurement was uninterpretable.
     *
     * <p>REQUIRES A QUOTA WINDOW LONGER THAN THIS STEP'S DEADLINE, and the caller must supply one (the scenarios
     * use an hour). "A fresh stream delivers exactly 0" is only sound while the quota STAYS exhausted: on a
     * per-minute plan the window can replenish inside the retry loop, the next stream then legitimately delivers
     * events again, and the step times out reporting an unenforced quota when nothing is wrong. Do not "simplify"
     * the plan back to per-minute.
     */
    @When("I invoke the SSE API at gateway context {string} using access token {string} requesting {int} events tagged {string} until its event quota throttles the stream to zero within {int} seconds")
    public void invokeSseUntilThrottledToZero(String context, String accessToken, int events, String tag,
                                              int timeoutSeconds) throws Exception {

        // The FIRST stream doubles as the routability gate: it retries the status while the freshly published API
        // becomes routable, so a non-zero count here means the arc really worked before the quota bit.
        int first = invokeSse(context, accessToken, events, tag, timeoutSeconds, THROTTLED_SSE_DELAY_MILLIS);
        Assert.assertTrue(first > 0, "The FIRST SSE stream on the quota-limited API delivered " + first + " events, "
                + "so the API never routed and the zero-delivery assertion below would be satisfied for the wrong "
                + "reason.");

        // Then re-open the stream until the traffic manager's verdict has landed and silences it. A plain execute
        // here, NOT the status-retry envelope: the route is already proven above, so retrying a non-200 would only
        // mask a regression.
        Integer settled = Utils.retryUntil(timeoutSeconds * 1000L,
                () -> openSseStream(context, accessToken, events, tag, THROTTLED_SSE_DELAY_MILLIS),
                received -> received == 0);

        Assert.assertNotNull(settled, "The SSE quota arc never completed a follow-up invocation within the deadline "
                + "(the first stream delivered " + first + " events).");
        Assert.assertEquals(settled.intValue(), 0, "The event quota never silenced the SSE stream: the last "
                + "invocation still delivered " + settled + " of " + events + " requested events (the first "
                + "delivered " + first + "). Once the traffic manager's verdict has landed a fresh stream on an "
                + "exhausted quota must deliver exactly 0.");
        // The measured trajectory, not just the verdict: a green run otherwise records nothing about WHERE the quota
        // bit, and that number is what tells an enforced quota apart from a stream that happened to be short.
        log.info("SSE event quota measured: first stream delivered " + first + " of " + events + " requested events, "
                + "a fresh stream after the verdict landed delivered " + settled);
    }

    /**
     * Opens ONE SSE stream through the gateway, publishes the response and returns the number of events that
     * arrived. {@code delayMillis} is the emitter's inter-frame cadence ({@code null} leaves the emitter's own fast
     * default): the smoke arc wants the whole stream to finish in well under a second, while a quota arc MUST
     * outlive the throttle decision's propagation — the quota is evaluated against Traffic-Manager state, so a
     * stream that completes in 50ms×N would finish before any decision could take effect and would look unthrottled
     * for a purely timing reason.
     */
    private int openSseStream(String context, String accessToken, int events, String tag, Integer delayMillis)
            throws IOException {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        Map<String, String> headers = new HashMap<>();
        headers.put("Authorization", "Bearer " + TestContext.resolve(accessToken).toString());
        headers.put("Accept", SSE_CONTENT_TYPE);

        HttpResponse streamed = execute(CurlOption.HttpMethod.GET,
                sseStreamUrl(resolvedContext, events, tag, delayMillis), headers, null);
        int received = countSseEvents(streamed.getData());
        TestContext.set(SSE_EVENTS_RECEIVED_KEY, received);
        return received;
    }

    /** {@code <gateway><context><SSE_TOPIC_PATH>?count=&tag=[&delayMs=]} — the emitter-bounded stream URL. */
    private String sseStreamUrl(String resolvedContext, int events, String tag, Integer delayMillis) {
        return Utils.getBaseGatewayUrl() + (resolvedContext.startsWith("/") ? "" : "/") + resolvedContext
                + SSE_TOPIC_PATH + "?count=" + events + "&tag="
                + Utils.urlEncode(Utils.resolveContextPlaceholders(tag))
                + (delayMillis == null ? "" : "&delayMs=" + delayMillis);
    }

    /**
     * Opens one SSE stream RETRYING THE STATUS while the freshly published API becomes routable (§11), and returns
     * the number of events that arrived.
     */
    private int invokeSse(String context, String accessToken, int events, String tag, int timeoutSeconds,
                          Integer delayMillis) throws Exception {

        String resolvedContext = Utils.resolveContextPlaceholders(context);
        String endpointUrl = sseStreamUrl(resolvedContext, events, tag, delayMillis);
        Map<String, String> headers = new HashMap<>();
        headers.put("Authorization", "Bearer " + TestContext.resolve(accessToken).toString());
        headers.put("Accept", SSE_CONTENT_TYPE);

        invokeUntilStatus(resolvedContext + SSE_TOPIC_PATH, accessToken, 200, timeoutSeconds,
                () -> execute(CurlOption.HttpMethod.GET, endpointUrl, headers, null));

        // The funnel published the accepted response; read it back rather than re-invoking (a second call would
        // open a second stream and desynchronise the backend cross-check).
        HttpResponse streamed = (HttpResponse) TestContext.get(HTTP_RESPONSE_KEY);
        int received = countSseEvents(streamed.getData());
        TestContext.set(SSE_EVENTS_RECEIVED_KEY, received);
        return received;
    }

    /** The smoke arc's exact claim: every event the emitter was asked for arrived through the gateway. */
    private void invokeSse(String context, String accessToken, int events, String tag, int timeoutSeconds,
                           int expectedDelivered, Integer delayMillis) throws Exception {

        int received = invokeSse(context, accessToken, events, tag, timeoutSeconds, delayMillis);
        HttpResponse streamed = (HttpResponse) TestContext.get(HTTP_RESPONSE_KEY);
        Assert.assertEquals(received, expectedDelivered, "The gateway delivered " + received + " SSE events but "
                + expectedDelivered + " were expected (" + events + " requested from the backend); stream body: "
                + streamed.getData());
    }

    /**
     * The legacy {@code eventsSent == eventsReceived} assertion, sourced from BOTH ends: the emitter's own record
     * of the stream it served (its {@code /streams} diagnostic, scoped by {@code tag}) versus what the preceding
     * step counted arriving through the gateway. Without this the received count alone could not distinguish "the
     * gateway forwarded every event" from "the backend only ever sent that many" — which is the whole point of
     * the legacy pairing. Also asserts the backend ran the stream to completion, so a stream cut short mid-flight
     * (a dropped connection that happened to leave a matching count) is not read as success.
     */
    @Then("The SSE backend should have sent every event the gateway delivered for tag {string}")
    public void sseBackendSentEveryDeliveredEvent(String tag) throws IOException {

        String resolvedTag = Utils.resolveContextPlaceholders(tag);
        int received = (int) TestContext.resolve(SSE_EVENTS_RECEIVED_KEY);
        String streamsUrl = Utils.getNodeBackendUrl(SSE_EMITTER_PORT) + "/streams?tag="
                + Utils.urlEncode(resolvedTag);
        // Intermediate read: consumed locally, so it must NOT overwrite the invocation's httpResponse (§7).
        HttpResponse diagnostic = SimpleHTTPClient.getInstance().doGet(streamsUrl, new HashMap<>());
        Assert.assertTrue(diagnostic != null && diagnostic.getResponseCode() == 200
                        && diagnostic.getData() != null && !diagnostic.getData().isBlank(),
                "Could not read the sse-emitter's stream diagnostic at " + streamsUrl + "; got="
                        + (diagnostic == null ? "null" : diagnostic.getResponseCode() + "/" + diagnostic.getData()));

        JSONObject diagnosticJson = new JSONObject(diagnostic.getData());
        JSONArray streams = diagnosticJson.getJSONArray("streams");
        Assert.assertEquals(streams.length(), 1, "Expected exactly one sse-emitter stream tagged '" + resolvedTag
                + "' (the tag must be unique per invocation); got: " + diagnostic.getData());
        JSONObject stream = streams.getJSONObject(0);
        int sent = stream.getInt("sent");
        Assert.assertNotEquals(sent, 0, "The sse-emitter backend served the stream but sent no events: "
                + diagnostic.getData());
        Assert.assertTrue(stream.getBoolean("completed"), "The sse-emitter did not run the stream to completion "
                + "(the connection was cut mid-stream): " + diagnostic.getData());
        Assert.assertEquals(received, sent, "The gateway delivered " + received + " of the " + sent
                + " SSE events the backend sent: " + diagnostic.getData());
    }

    /**
     * Events in a {@code text/event-stream} body: one per {@code data:} line. Counts lines rather than the
     * {@code \n\n} frame delimiter the gateway's own interceptor counts, so a trailing/duplicated blank line
     * cannot inflate the total.
     */
    private static int countSseEvents(String body) {

        if (body == null) {
            return 0;
        }
        int events = 0;
        for (String line : body.split("\n")) {
            if (line.startsWith("data:")) {
                events++;
            }
        }
        return events;
    }

    /**
     * Invokes a deployed API through the gateway with {@link SimpleHTTPClient#doRequestCollectingHeader} — NOT the
     * shared {@link #execute} funnel — so that MULTI-VALUED response headers are preserved and can be asserted
     * exactly. The shared {@code HttpResponse.getHeaders()} returns a {@code Map<String,String>}, which cannot hold
     * two values for one header name, so the generic header-assertion steps ({@code The response header … should …})
     * are structurally blind to a backend that emits the same header twice (e.g. two {@code Set-Cookie}s). This step
     * reads every value of the named header instead and asserts BOTH the exact count AND the exact (sorted) set of
     * values, so a gateway that COLLAPSED the duplicates (one value), duplicated one of them (two identical values)
     * or added a third would each fail. The shared {@code HttpResponse} type is deliberately left unchanged:
     * widening it to hold multi-valued headers is a cross-cutting change to a shared module and out of scope for
     * this assertion, which is why the raw-client primitive is used here rather than the usual funnel.
     *
     * <p>It goes through {@code SimpleHTTPClient} (Apache, trust-all + {@code NoopHostnameVerifier}) rather than
     * the JDK {@code java.net.http.HttpClient} this step first used: the container certificate is
     * {@code CN=localhost} / SAN {@code DNSName: localhost}, and the JDK client always forces
     * {@code endpointIdentificationAlgorithm=HTTPS} with no API to disable it — so on any host where
     * testcontainers publishes the gateway on an IP (colima/remote docker → {@code https://<ip>:<port>}) EVERY
     * attempt died with an SSLHandshakeException and the step timed out with "last status -1".
     *
     * <p>Does NOT publish {@code httpResponse} (the raw response is not the shared type the generic assertion
     * steps read), so it self-asserts the status and headers; it still clears any prior {@code httpResponse}
     * first, so a throw cannot leave a stale response for a following assertion (§7). Retries the whole invocation
     * until it returns 200 (a freshly published API takes a moment to become routable) — but a 200 whose header
     * count/values are wrong is NOT retried, so a genuine collapse surfaces as an assertion failure rather than a
     * timeout.</p>
     *
     * <p>LIMITATION: {@code expectedValuesCsv} is comma-split, so an expected header value that itself CONTAINS a
     * comma cannot be expressed — the common case being a dated {@code Set-Cookie}
     * ({@code …; Expires=Wed, 21 Oct 2026 …}), which would be read as two values and fail the count assertion.
     * Neither scenario using this step needs one today. If one ever does, take the markers as a DataTable instead
     * (see {@code LoggingSteps#logFileShouldGainLineContainingAll}, which uses that form for the same reason)
     * rather than inventing a second delimiter.</p>
     */
    @When("I invoke the API at gateway context {string} with method {string} using access token {string} and assert the response carries exactly {int} {string} headers with values {string} within {int} seconds")
    public void invokeAndAssertMultiValuedHeader(String context, String httpMethod, String accessToken,
                                                 int expectedCount, String headerName, String expectedValuesCsv,
                                                 int timeoutSeconds) throws Exception {

        TestContext.remove(HTTP_RESPONSE_KEY);
        String resolvedContext = Utils.resolveContextPlaceholders(context);
        String token = TestContext.resolve(accessToken).toString();
        String base = Utils.getBaseGatewayUrl();
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        String endpointUrl = base + (resolvedContext.startsWith("/") ? "" : "/") + resolvedContext;
        List<String> expectedValues = Arrays.stream(expectedValuesCsv.split(","))
                .map(String::trim).sorted().collect(Collectors.toList());

        Map<String, String> requestHeaders = Identity.bearerHeaders(token);
        AtomicInteger lastStatus = new AtomicInteger(-1);
        // Retry only ROUTABILITY (a non-200 while the gateway warms up); once a 200 arrives its headers ARE the
        // answer and are asserted below — a collapsed header set must fail, not be polled away.
        List<String> observed = Utils.retryUntil(timeoutSeconds * 1000L, () -> {
            SimpleHTTPClient.MultiValuedHeaderResult result = SimpleHTTPClient.getInstance()
                    .doRequestCollectingHeader(httpMethod, endpointUrl, requestHeaders, headerName);
            lastStatus.set(result.getStatusCode());
            if (result.getStatusCode() != 200) {
                return null;
            }
            return result.getHeaderValues();
        }, result -> true);

        Assert.assertNotNull(observed, "The API at " + resolvedContext + " never returned 200 within the deadline "
                + "(last status " + lastStatus.get() + "), so the '" + headerName + "' headers could not be asserted.");
        List<String> observedSorted = new ArrayList<>(observed);
        Collections.sort(observedSorted);
        Assert.assertEquals(observed.size(), expectedCount, "The gateway returned " + observed.size() + " '"
                + headerName + "' header(s) but exactly " + expectedCount + " were expected — the duplicate headers "
                + "were collapsed or multiplied. Observed values: " + observed);
        Assert.assertEquals(observedSorted, expectedValues, "The '" + headerName + "' header values did not match "
                + "exactly. Observed (sorted): " + observedSorted + "; expected (sorted): " + expectedValues);
    }
}
