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

import io.cucumber.datatable.DataTable;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import org.json.JSONArray;
import org.json.JSONObject;
import org.testng.Assert;
import org.wso2.am.integration.cucumbertests.utils.Identity;
import org.wso2.am.integration.cucumbertests.utils.Requests;
import org.wso2.am.integration.cucumbertests.utils.TestContext;
import org.wso2.am.integration.cucumbertests.utils.Utils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.wso2.am.integration.test.utils.Constants;
import org.wso2.am.testcontainers.ApimRuntime;
import org.wso2.am.testcontainers.ContainerLogHistory;
import org.wso2.carbon.automation.test.utils.http.client.HttpResponse;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Logging glue — the two devops logging APIs and the server log files they drive. Ports
 * CorrelationLoggingTest and APILoggingTest.
 *
 * <p>Two independent product surfaces live here because they are configured the same way (the devops API,
 * basic-auth as the super admin) and verified the same way (by reading a log file out of the running
 * container):
 *
 * <ul>
 *   <li><b>Correlation logging</b> — {@code /api/am/devops/v0/config/correlation} toggles the five components
 *       ({@code http, jdbc, ldap, synapse, method-calls}) named in {@code api-manager.xml}, and the enabled
 *       ones emit into {@code repository/logs/correlation.log}. Config is persisted in
 *       {@code AM_CORRELATION_CONFIGS}, which is why it survives a restart.</li>
 *   <li><b>Per-API logging</b> — {@code /api/am/devops/v0/tenant-logs/{tenant}/apis} sets a log level per API
 *       or per API resource, and {@code FULL} makes the gateway emit into {@code repository/logs/api.log}.</li>
 * </ul>
 *
 * <h2>Reading the log files</h2>
 * A scenario records a boot-scoped position in the container's retained log history, performs an action,
 * and asserts only over text appended after that position. The mark survives rollover; evidence from an earlier
 * scenario or boot cannot satisfy it. Separate files and components have separate marks.
 *
 * <h2>On the marker strings</h2>
 * The markers the features match are the literals the product actually emits, not the loose substrings legacy
 * used. This matters because legacy's matchers over-match badly:
 * <ul>
 *   <li>{@code isHTTPLogLine} matched any line containing {@code "HTTP"}. But {@code |HTTP|} also appears in
 *       the synapse {@code ROUND-TRIP LATENCY} / {@code BACKEND LATENCY} lines and in the gateway
 *       {@code LogsHandler} line — and the {@code LogsHandler} line is gated on the <b>method-calls</b>
 *       component, not {@code http}. The genuine {@code http} component is the Tomcat
 *       {@code RequestCorrelationIdValve}, which emits {@code |HTTP-In-Request|} / {@code |HTTP-In-Response|}
 *       for SERVLET traffic (9443: publisher/devportal/admin/devops REST) and nothing at all for gateway
 *       traffic, which goes through the Synapse passthrough NIO transport and never enters the Catalina
 *       pipeline. So the features here provoke {@code http} lines with a management-plane call, and match
 *       {@code |HTTP-In-Request|}.</li>
 *   <li>{@code isMethodCallsLogLine} additionally matched the application NAME, so any line merely mentioning
 *       the app satisfied it. The real token is {@code |METHOD|}.</li>
 * </ul>
 */
public class LoggingSteps {

    private static final Logger logger = LoggerFactory.getLogger(LoggingSteps.class);

    /** The component list {@code api-manager.xml} declares, in the order the devops API returns them. */
    private static final List<String> CORRELATION_COMPONENTS =
            Arrays.asList("http", "jdbc", "ldap", "synapse", "method-calls");

    /** Seeded into {@code AM_CORRELATION_PROPERTIES} for the jdbc component only. */
    private static final List<String> JDBC_DENIED_THREADS = Arrays.asList(
            "MessageDeliveryTaskThreadPool", "HumanTaskServer", "BPELServer", "CarbonDeploymentSchedulerThread");

    private static final String CORRELATION_CONFIG_PATH = "api/am/devops/v0/config/correlation";
    private static final String TENANT_LOGS_PATH = "api/am/devops/v0/tenant-logs/";

    /** Context key prefix under which {@link #iRecordLogFileLength} stores a file's marked position. */
    private static final String LOG_MARK_PREFIX = "logFileMark::";
    private static final long LOG_EFFECT_POLL_MILLIS = 1000L;

    // ---------------------------------------------------------------------------------------------
    // Correlation logging configuration
    // ---------------------------------------------------------------------------------------------

    /** Reads the current correlation configuration. Non-asserting. */
    @When("I retrieve the correlation logging configuration")
    public void iRetrieveTheCorrelationConfiguration() throws IOException {
        Requests.get(Utils.getBaseUrl() + CORRELATION_CONFIG_PATH, devopsHeaders());
    }

    /**
     * Enables exactly the named components and disables every other one, in a single PUT — the devops API
     * takes the whole document, so "enable synapse" always means "and disable the other four". Pass an empty
     * string to disable everything. Non-asserting.
     */
    @When("I enable only the correlation logging components {string}")
    public void iEnableOnlyTheCorrelationComponents(String componentsCsv) throws IOException {
        Set<String> enabled = parseComponents(componentsCsv);
        Requests.put(Utils.getBaseUrl() + CORRELATION_CONFIG_PATH, devopsHeaders(),
                correlationPayload(enabled).toString(), "application/json");
    }

    /**
     * Asserts the response body is the correlation configuration document with exactly the named components
     * enabled — all five present, each carrying the right {@code enabled} flag, and jdbc carrying its
     * {@code deniedThreads} property. Component order is deliberately not significant because the API does not
     * guarantee a database-independent order for the returned array.
     */
    @Then("The correlation configuration should have exactly the components {string} enabled")
    public void theCorrelationConfigurationShouldHaveEnabled(String componentsCsv) {
        Set<String> expected = parseComponents(componentsCsv);
        String body = responseBody();
        JSONArray components = new JSONObject(body).getJSONArray("components");

        Assert.assertEquals(components.length(), CORRELATION_COMPONENTS.size(),
                "Correlation configuration should list every declared component. Body: " + body);

        Map<String, JSONObject> actualByName = new HashMap<>();
        for (int i = 0; i < components.length(); i++) {
            JSONObject component = components.getJSONObject(i);
            String name = component.getString("name");
            Assert.assertTrue(CORRELATION_COMPONENTS.contains(name),
                    "Unexpected correlation component '" + name + "'. Body: " + body);
            Assert.assertFalse(actualByName.containsKey(name),
                    "Duplicate correlation component '" + name + "'. Body: " + body);
            actualByName.put(name, component);
        }
        Assert.assertEquals(actualByName.keySet(), new LinkedHashSet<>(CORRELATION_COMPONENTS),
                "Correlation configuration should contain exactly the declared components. Body: " + body);

        for (String name : CORRELATION_COMPONENTS) {
            JSONObject component = actualByName.get(name);
            Assert.assertEquals(component.getString("enabled"), Boolean.toString(expected.contains(name)),
                    "Component '" + name + "' has the wrong enabled flag. Body: " + body);

            JSONArray properties = component.getJSONArray("properties");
            if ("jdbc".equals(name)) {
                Assert.assertEquals(properties.length(), 1,
                        "jdbc should carry exactly its deniedThreads property. Body: " + body);
                JSONObject denied = properties.getJSONObject(0);
                Assert.assertEquals(denied.getString("name"), "deniedThreads", "Body: " + body);
                List<String> actual = new ArrayList<>();
                JSONArray value = denied.getJSONArray("value");
                for (int v = 0; v < value.length(); v++) {
                    actual.add(value.getString(v));
                }
                Assert.assertEquals(actual, JDBC_DENIED_THREADS,
                        "jdbc deniedThreads should be the seeded defaults. Body: " + body);
            } else {
                Assert.assertEquals(properties.length(), 0,
                        "Component '" + name + "' should carry no properties. Body: " + body);
            }
        }
    }

    /** Waits for an enabled gateway logging configuration to emit its marker on successful API traffic. */
    @When("I wait until the gateway log file {string} records marker {string} for API context {string} using access token {string} within {int} seconds")
    public void waitForGatewayLogEffect(String fileName, String marker, String context, String accessToken,
                                        int timeoutSeconds) throws InterruptedException, IOException {

        String expected = Utils.resolveContextPlaceholders(marker);
        String resolvedContext = Utils.resolveContextPlaceholders(context);
        LogProbe result = Utils.retryUntilWithInterval(timeoutSeconds * 1000L, LOG_EFFECT_POLL_MILLIS,
                () -> gatewayLogProbe(fileName, expected, resolvedContext, accessToken),
                probe -> probe.markerPresent);
        Assert.assertTrue(result != null && result.responseCode == 200 && result.markerPresent,
                "Gateway log marker '" + expected + "' did not become effective for context " + resolvedContext
                        + " within " + timeoutSeconds + "s; last probe: " + result);
    }

    /**
     * Waits until real, successful requests observe the disabled state for a complete quiet interval. A marker
     * resets the interval; the feature's separate measured request and full negative observation window remain.
     */
    @When("I verify the gateway log file {string} has no marker {string} for API context {string} using access token {string} for {int} seconds within {int} seconds")
    public void verifyGatewayLogEffectAbsent(String fileName, String marker, String context, String accessToken,
                                             int quietSeconds, int timeoutSeconds)
            throws InterruptedException, IOException {

        String expected = Utils.resolveContextPlaceholders(marker);
        String resolvedContext = Utils.resolveContextPlaceholders(context);
        AtomicLong quietSince = new AtomicLong(0L);
        LogProbe result = Utils.retryUntilWithInterval(timeoutSeconds * 1000L, LOG_EFFECT_POLL_MILLIS, () -> {
            LogProbe probe = gatewayLogProbe(fileName, expected, resolvedContext, accessToken);
            if (probe.markerPresent) {
                quietSince.set(0L);
            } else if (quietSince.get() == 0L) {
                quietSince.set(System.currentTimeMillis());
            }
            return new LogProbe(probe.responseCode, probe.markerPresent, quietSince.get());
        }, probe -> !probe.markerPresent && probe.quietSince > 0L
                && System.currentTimeMillis() - probe.quietSince >= quietSeconds * 1000L);
        Assert.assertTrue(result != null && result.responseCode == 200 && !result.markerPresent
                        && result.quietSince > 0L
                        && System.currentTimeMillis() - result.quietSince >= quietSeconds * 1000L,
                "Gateway log marker '" + expected + "' did not remain absent for " + quietSeconds
                        + "s within " + timeoutSeconds + "s; last probe: " + result);
    }

    /** Waits for the Tomcat HTTP marker on successful Publisher REST traffic. */
    @When("I wait until the control-plane log file {string} records marker {string} through Publisher API reads within {int} seconds")
    public void waitForControlPlaneLogEffect(String fileName, String marker, int timeoutSeconds)
            throws InterruptedException, IOException {

        String expected = Utils.resolveContextPlaceholders(marker);
        LogProbe result = Utils.retryUntilWithInterval(timeoutSeconds * 1000L, LOG_EFFECT_POLL_MILLIS,
                () -> controlPlaneLogProbe(fileName, expected), probe -> probe.markerPresent);
        Assert.assertTrue(result != null && result.responseCode == 200 && result.markerPresent,
                "Control-plane log marker '" + expected + "' did not become effective within " + timeoutSeconds
                        + "s; last probe: " + result);
    }

    /** Establishes a marker-free interval using successful Publisher REST reads. */
    @When("I verify the control-plane log file {string} has no marker {string} through Publisher API reads for {int} seconds within {int} seconds")
    public void verifyControlPlaneLogEffectAbsent(String fileName, String marker, int quietSeconds,
                                                  int timeoutSeconds)
            throws InterruptedException, IOException {

        String expected = Utils.resolveContextPlaceholders(marker);
        AtomicLong quietSince = new AtomicLong(0L);
        LogProbe result = Utils.retryUntilWithInterval(timeoutSeconds * 1000L, LOG_EFFECT_POLL_MILLIS, () -> {
            LogProbe probe = controlPlaneLogProbe(fileName, expected);
            if (probe.markerPresent) {
                quietSince.set(0L);
            } else if (quietSince.get() == 0L) {
                quietSince.set(System.currentTimeMillis());
            }
            return new LogProbe(probe.responseCode, probe.markerPresent, quietSince.get());
        }, probe -> !probe.markerPresent && probe.quietSince > 0L
                && System.currentTimeMillis() - probe.quietSince >= quietSeconds * 1000L);
        Assert.assertTrue(result != null && result.responseCode == 200 && !result.markerPresent
                        && result.quietSince > 0L
                        && System.currentTimeMillis() - result.quietSince >= quietSeconds * 1000L,
                "Control-plane log marker '" + expected + "' did not remain absent for " + quietSeconds
                        + "s within " + timeoutSeconds + "s; last probe: " + result);
    }

    private LogProbe gatewayLogProbe(String fileName, String marker, String context, String accessToken)
            throws IOException {

        ContainerLogHistory.Mark mark = container().readGatewayLogHistory(fileName).mark();
        new APIInvocationSteps().invokeApiByContextOnce(context, "GET", accessToken, "");
        HttpResponse response = (HttpResponse) TestContext.get("httpResponse");
        Assert.assertTrue(response != null && response.getResponseCode() == 200,
                "Readiness traffic to " + context + " must succeed while checking logging propagation; got "
                        + (response == null ? "no response" : response.getResponseCode() + " / "
                        + response.getData()));
        return new LogProbe(response.getResponseCode(),
                containsMarker(container().readGatewayLogHistory(fileName).since(mark), marker), 0L);
    }

    private LogProbe controlPlaneLogProbe(String fileName, String marker) throws IOException {

        ContainerLogHistory.Mark mark = container().readControlPlaneLogHistory(fileName).mark();
        new PublisherBaseSteps().iRetrieveAllApis();
        HttpResponse response = (HttpResponse) TestContext.get("httpResponse");
        Assert.assertTrue(response != null && response.getResponseCode() == 200,
                "Publisher API read used as logging readiness traffic must succeed; got "
                        + (response == null ? "no response" : response.getResponseCode() + " / "
                        + response.getData()));
        return new LogProbe(response.getResponseCode(),
                containsMarker(container().readControlPlaneLogHistory(fileName).since(mark), marker), 0L);
    }

    private static final class LogProbe {
        private final int responseCode;
        private final boolean markerPresent;
        private final long quietSince;

        private LogProbe(int responseCode, boolean markerPresent, long quietSince) {
            this.responseCode = responseCode;
            this.markerPresent = markerPresent;
            this.quietSince = quietSince;
        }

        @Override
        public String toString() {
            return "HTTP " + responseCode + ", markerPresent=" + markerPresent + ", quietSince=" + quietSince;
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Per-API logging configuration (devops tenant-logs)
    // ---------------------------------------------------------------------------------------------

    /** Lists per-API log levels for a tenant. Non-asserting. */
    @When("I retrieve the per-API log levels for tenant {string}")
    public void iRetrievePerApiLogLevels(String tenant) throws IOException {
        Requests.get(Utils.getBaseUrl() + TENANT_LOGS_PATH + tenant + "/apis", devopsHeaders());
    }

    /** Lists per-API log levels for a tenant filtered to one level (e.g. {@code full}). Non-asserting. */
    @When("I retrieve the per-API log levels for tenant {string} filtered to level {string}")
    public void iRetrievePerApiLogLevelsFiltered(String tenant, String level) throws IOException {
        Requests.get(Utils.getBaseUrl() + TENANT_LOGS_PATH + tenant + "/apis?log-level=" + level,
                devopsHeaders());
    }

    /** Sets an API-wide log level. Non-asserting. */
    @When("I set the log level of API {string} to {string} for tenant {string}")
    public void iSetApiLogLevel(String apiId, String level, String tenant) throws IOException {
        String actualApiId = TestContext.resolve(apiId).toString();
        JSONObject payload = new JSONObject().put("logLevel", level);
        Requests.put(Utils.getBaseUrl() + TENANT_LOGS_PATH + tenant + "/apis/" + actualApiId,
                devopsHeaders(), payload.toString(), "application/json");
    }

    /** Sets a log level scoped to one resource (verb + path) of an API. Non-asserting. */
    @When("I set the log level of API {string} to {string} for resource {string} {string} in tenant {string}")
    public void iSetResourceLogLevel(String apiId, String level, String verb, String path, String tenant)
            throws IOException {
        String actualApiId = TestContext.resolve(apiId).toString();
        JSONObject payload = new JSONObject()
                .put("logLevel", level)
                .put("resourceMethod", verb)
                .put("resourcePath", path);
        Requests.put(Utils.getBaseUrl() + TENANT_LOGS_PATH + tenant + "/apis/" + actualApiId,
                devopsHeaders(), payload.toString(), "application/json");
    }

    /**
     * Asserts the tenant-logs listing carries an entry for the API with exactly these four field values.
     * Pass {@code null} for {@code resourceMethod}/{@code resourcePath} to match the API-wide entry.
     *
     * <p>Legacy asserted the WHOLE listing equalled a one- or two-entry document, which only holds on a server
     * whose entire API inventory belongs to that one test. The container is shared here, so the portable form
     * of the same claim is that the API under test appears with precisely the expected shape. The
     * discriminating power legacy got from exact equality is recovered by the negative below.
     */
    @Then("The per-API log listing should contain API {string} at level {string} for resource {string} {string}")
    public void theListingShouldContain(String apiId, String level, String resourceMethod, String resourcePath) {
        String actualApiId = TestContext.resolve(apiId).toString();
        String body = responseBody();
        JSONArray apis = new JSONObject(body).getJSONArray("apis");

        for (int i = 0; i < apis.length(); i++) {
            JSONObject entry = apis.getJSONObject(i);
            if (!actualApiId.equals(entry.optString("apiId", null))) {
                continue;
            }
            if (!matches(entry, "resourceMethod", resourceMethod) || !matches(entry, "resourcePath", resourcePath)) {
                continue;
            }
            Assert.assertEquals(entry.getString("logLevel"), level,
                    "API '" + actualApiId + "' is listed at the wrong log level. Body: " + body);
            return;
        }
        Assert.fail("No entry for API '" + actualApiId + "' with resourceMethod=" + resourceMethod
                + " resourcePath=" + resourcePath + " in the tenant-logs listing. Body: " + body);
    }

    /** Asserts the listing carries NO entry at all for an API — used against the {@code log-level} filter. */
    @Then("The per-API log listing should not contain API {string}")
    public void theListingShouldNotContain(String apiId) {
        String actualApiId = TestContext.resolve(apiId).toString();
        String body = responseBody();
        JSONArray apis = new JSONObject(body).getJSONArray("apis");

        for (int i = 0; i < apis.length(); i++) {
            if (actualApiId.equals(apis.getJSONObject(i).optString("apiId", null))) {
                Assert.fail("API '" + actualApiId + "' should not appear in this listing. Body: " + body);
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Container log files
    // ---------------------------------------------------------------------------------------------

    /**
     * Marks a server log file's current end, so later assertions consider only what is appended after this
     * point. The mark is per file name, so a scenario can track correlation.log and api.log independently.
     */
    @When("I mark the current end of the server log file {string}")
    public void iRecordLogFileLength(String fileName) {
        TestContext.set(LOG_MARK_PREFIX + fileName, container().readGatewayLogHistory(fileName).mark());
    }

    /** Marks a control-plane log for a management-plane assertion. */
    @When("I mark the current end of the control-plane server log file {string}")
    public void iRecordControlPlaneLogFileLength(String fileName) {
        TestContext.set(LOG_MARK_PREFIX + "control-plane::" + fileName,
                container().readControlPlaneLogHistory(fileName).mark());
    }

    /**
     * Polls until a line appended after the mark contains {@code marker}, or fails with the appended text so
     * the actual log content is visible in the report rather than just "expected true but found false".
     */
    @Then("The server log file {string} should gain a line containing {string} within {int} seconds")
    public void logFileShouldGainLine(String fileName, String marker, int seconds) throws InterruptedException {
        String expected = Utils.resolveContextPlaceholders(marker);
        String appended = Utils.retryUntil(seconds * 1000L,
                () -> appendedSinceMark(fileName),
                text -> containsMarker(text, expected));
        Assert.assertTrue(appended != null && containsMarker(appended, expected),
                "No line containing '" + expected + "' was appended to " + fileName + " within " + seconds
                        + "s. Appended since the mark:\n" + appended);
    }

    /** Polls the control-plane log until a line appended after the mark contains the marker. */
    @Then("The control-plane server log file {string} should gain a line containing {string} within {int} seconds")
    public void controlPlaneLogFileShouldGainLine(String fileName, String marker, int seconds)
            throws InterruptedException {
        String expected = Utils.resolveContextPlaceholders(marker);
        String appended = Utils.retryUntil(seconds * 1000L,
                () -> appendedSinceControlPlaneMark(fileName),
                text -> containsMarker(text, expected));
        Assert.assertTrue(appended != null && containsMarker(appended, expected),
                "No line containing '" + expected + "' was appended to the control-plane " + fileName
                        + " within " + seconds + "s. Appended since the mark:\n" + appended);
    }

    /** Waits for the control-plane log window and asserts that the marker is absent. */
    @Then("The control-plane server log file {string} should gain no line containing {string} within {int} seconds")
    public void controlPlaneLogFileShouldNotGainLine(String fileName, String marker, int seconds)
            throws InterruptedException {
        String unexpected = Utils.resolveContextPlaceholders(marker);
        Thread.sleep(seconds * 1000L);
        String appended = appendedSinceControlPlaneMark(fileName);
        if (containsMarker(appended, unexpected)) {
            Assert.fail("A line containing '" + unexpected + "' was appended to the control-plane " + fileName
                    + " but none was expected. Appended since the mark:\n" + appended);
        }
    }

    /**
     * Polls until ONE line appended after the mark contains EVERY supplied marker, in any order.
     *
     * <p>The single-marker variant above can only pin co-occurrence by making the caller spell out one contiguous
     * substring, which silently pins FIELD ORDER as well. That is unsafe against a JSON log line built from a
     * {@code HashMap} and serialised with Gson (the ELK analytics event is exactly that): field order is bucket
     * order, so adding one attribute upstream can resize the table, reorder the output and break the assertion —
     * reported as "the log never gained the line", which reads as "the product stopped logging" rather than as a
     * brittle test. Asserting the markers SEPARATELY is not equivalent either: N single-marker calls can each be
     * satisfied by a DIFFERENT line, losing the same-event guarantee. This step keeps that guarantee and drops the
     * ordering assumption, which is the only accidental part.
     *
     * <p>On failure it reports the appended line that matched the MOST markers and names the ones it lacked, so a
     * genuine reorder or a genuinely missing field are distinguishable in the report.
     *
     * @param fileName server log file, relative to the container's log directory
     * @param seconds  poll budget
     * @param markers  one marker per row, single column; each is placeholder-resolved
     */
    @Then("The server log file {string} should gain a line containing all of the following within {int} seconds")
    public void logFileShouldGainLineContainingAll(String fileName, int seconds, DataTable markers)
            throws InterruptedException {

        List<String> expected = new ArrayList<>();
        for (String raw : markers.asList()) {
            expected.add(Utils.resolveContextPlaceholders(raw));
        }
        Assert.assertFalse(expected.isEmpty(), "No markers supplied — the assertion would be vacuous.");
        String appended = Utils.retryUntil(seconds * 1000L,
                () -> appendedSinceMark(fileName),
                text -> containsAllOnOneLine(text, expected));
        Assert.assertTrue(appended != null && containsAllOnOneLine(appended, expected),
                "No single line containing all of " + expected + " was appended to " + fileName + " within "
                        + seconds + "s. " + closestLineReport(appended, expected)
                        + "\nAppended since the mark:\n" + appended);
    }

    /**
     * Asserts one structured ELK analytics event by parsing its JSON properties, so callers can check exact
     * identity/status values and numeric latency fields without pinning serialized JSON field order. Expected
     * values are exact strings, {@code <number>}, or {@code <present>}.
     */
    @Then("The server log file {string} should gain event {string} for API {string} with these fields within {int} seconds")
    public void logFileShouldGainAnalyticsEvent(String fileName, String event, String apiName, int seconds,
                                                DataTable expectedTable) throws InterruptedException {
        String expectedApiName = Utils.resolveContextPlaceholders(apiName);
        Map<String, String> expectedFields = new HashMap<>();
        List<List<String>> rows = expectedTable.asLists(String.class);
        Assert.assertTrue(rows.size() > 1 && rows.get(0).equals(Arrays.asList("field", "expected")),
                "Analytics event expectations must have a 'field | expected' header.");
        for (int i = 1; i < rows.size(); i++) {
            Assert.assertEquals(rows.get(i).size(), 2, "Each analytics expectation must have two columns.");
            expectedFields.put(rows.get(i).get(0), Utils.resolveContextPlaceholders(rows.get(i).get(1)));
        }
        Assert.assertFalse(expectedFields.isEmpty(), "No analytics event fields supplied.");

        String eventPrefix = "apimMetrics: " + event + ", properties :";
        String appended = Utils.retryUntil(seconds * 1000L,
                () -> appendedSinceMark(fileName),
                text -> matchingAnalyticsEvent(text, eventPrefix, expectedApiName, expectedFields) != null);
        JSONObject actual = matchingAnalyticsEvent(appended, eventPrefix, expectedApiName, expectedFields);
        Assert.assertNotNull(actual, "No " + event + " analytics event for API '" + expectedApiName
                + "' with expected fields " + expectedFields + " was appended to " + fileName + " within "
                + seconds + "s. Appended since the mark:\n" + appended);
    }

    private static JSONObject matchingAnalyticsEvent(String text, String eventPrefix, String apiName,
                                                      Map<String, String> expectedFields) {
        if (text == null) {
            return null;
        }
        for (String line : text.split("\\R")) {
            int prefixIndex = line.indexOf(eventPrefix);
            if (prefixIndex < 0) {
                continue;
            }
            try {
                JSONObject event = new JSONObject(line.substring(prefixIndex + eventPrefix.length()).trim());
                if (!apiName.equals(event.optString("apiName", null))) {
                    continue;
                }
                boolean matches = true;
                for (Map.Entry<String, String> expected : expectedFields.entrySet()) {
                    String field = expected.getKey();
                    String value = Utils.resolveContextPlaceholders(expected.getValue());
                    if ("eventType".equals(field)) {
                        String actualEventType = eventPrefix.endsWith("apim:response, properties :") ? "response"
                                : eventPrefix.endsWith("apim:faulty, properties :") ? "fault" : null;
                        if (!value.equals(actualEventType)) {
                            matches = false;
                            break;
                        }
                        continue;
                    }
                    Object actual = jsonField(event, field);
                    if (actual == null || JSONObject.NULL.equals(actual)) {
                        matches = false;
                        break;
                    }
                    if ("<number>".equals(value)) {
                        if (!(actual instanceof Number number) || !Double.isFinite(number.doubleValue())
                                || number.doubleValue() < 0) {
                            matches = false;
                            break;
                        }
                    } else if ("<present>".equals(value)) {
                        if (actual.toString().isEmpty()) {
                            matches = false;
                            break;
                        }
                    } else if (!value.equals(actual.toString())) {
                        matches = false;
                        break;
                    }
                }
                if (matches) {
                    return event;
                }
            } catch (RuntimeException ignored) {
                // Keep polling while the log write is in progress; malformed lines appear in the final diagnostics.
            }
        }
        return null;
    }

    private static Object jsonField(JSONObject object, String fieldPath) {
        Object current = object;
        for (String segment : fieldPath.split("\\.")) {
            if (!(current instanceof JSONObject currentObject) || !currentObject.has(segment)) {
                return null;
            }
            current = currentObject.opt(segment);
        }
        return current;
    }

    /** True when at least one appended line contains every marker (order-independent). */
    private static boolean containsAllOnOneLine(String appended, List<String> markers) {
        if (appended == null) {
            return false;
        }
        for (String line : appended.split("\\R")) {
            boolean all = true;
            for (String marker : markers) {
                if (!line.contains(marker)) {
                    all = false;
                    break;
                }
            }
            if (all) {
                return true;
            }
        }
        return false;
    }

    /** Diagnostic: the appended line matching the most markers, and which ones it lacked. */
    private static String closestLineReport(String appended, List<String> markers) {
        if (appended == null || appended.isBlank()) {
            return "Nothing was appended at all.";
        }
        String bestLine = null;
        List<String> bestMissing = null;
        for (String line : appended.split("\\R")) {
            List<String> missing = new ArrayList<>();
            for (String marker : markers) {
                if (!line.contains(marker)) {
                    missing.add(marker);
                }
            }
            if (bestMissing == null || missing.size() < bestMissing.size()) {
                bestMissing = missing;
                bestLine = line;
            }
        }
        return "Closest appended line was missing " + bestMissing + ":\n  " + bestLine;
    }

    /**
     * Asserts the log file contains {@code marker} ANYWHERE, without requiring a mark.
     *
     * <p>The sibling of {@link #logFileShouldGainLine} for a line that was written BEFORE the scenario could
     * have marked anything — in practice a startup line. {@link #appendedSinceMark} deliberately throws when the
     * file was never marked, and a mark taken inside the scenario is by definition after boot, so a
     * "should gain" assertion can never see a boot-time line. Reading the whole file is the only sound way to
     * assert on one.
     *
     * <p>Retried rather than read once: a scenario can start before a late startup line is flushed, and the
     * shared retry envelope is what every other timing-sensitive read here uses.
     *
     * <p>Only for content whose writer is NOT the scenario. When the scenario causes the line, use
     * {@link #logFileShouldGainLine} — a whole-file match there would also be satisfied by an identical line an
     * EARLIER scenario provoked, which is exactly the false pass the mark exists to prevent.
     */
    @Then("The server log file {string} should contain a line containing {string} within {int} seconds")
    public void logFileShouldContainLine(String fileName, String marker, int seconds) throws InterruptedException {
        String expected = Utils.resolveContextPlaceholders(marker);
        String content = Utils.retryUntil(seconds * 1000L,
                () -> container().readGatewayLogHistory(fileName).text(),
                text -> containsMarker(text, expected));
        Assert.assertTrue(content != null && containsMarker(content, expected),
                "No line containing '" + expected + "' was found anywhere in " + fileName + " within " + seconds
                        + "s.");
    }

    /**
     * Waits out a settle period and then asserts NO line appended after the mark contains {@code marker}.
     *
     * <p>The wait is deliberate and cannot be shortened into a poll: proving absence means giving the server
     * the same time to write the line that the positive assertion would have allowed it. (Legacy wrapped its
     * negative in the same retry-until-it-passes loop as its positive, which would have accepted the very
     * first sample and so never really waited.)
     */
    @Then("The server log file {string} should gain no line containing {string} within {int} seconds")
    public void logFileShouldNotGainLine(String fileName, String marker, int seconds)
            throws InterruptedException {
        String unexpected = Utils.resolveContextPlaceholders(marker);
        Thread.sleep(seconds * 1000L);
        String appended = appendedSinceMark(fileName);
        if (containsMarker(appended, unexpected)) {
            Assert.fail("A line containing '" + unexpected + "' was appended to " + fileName
                    + " but none was expected. Appended since the mark:\n" + appended);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    /** Devops APIs are basic-auth only; they take the acting actor's carbon credentials. */
    private Map<String, String> devopsHeaders() {
        Map<String, String> headers = Identity.actingBasicAuthHeaders();
        headers.put(Constants.REQUEST_HEADERS.CONTENT_TYPE, "application/json");
        headers.put("Accept", "application/json");
        return headers;
    }

    private static Set<String> parseComponents(String componentsCsv) {
        Set<String> parsed = new LinkedHashSet<>();
        for (String raw : componentsCsv.split(",")) {
            String name = raw.trim();
            if (name.isBlank()) {
                continue;
            }
            if (!CORRELATION_COMPONENTS.contains(name)) {
                throw new IllegalArgumentException("'" + name + "' is not a declared correlation component "
                        + CORRELATION_COMPONENTS);
            }
            parsed.add(name);
        }
        return parsed;
    }

    /** Builds the whole configuration document with exactly {@code enabled} switched on. */
    private static JSONObject correlationPayload(Set<String> enabled) {
        JSONArray components = new JSONArray();
        for (String name : CORRELATION_COMPONENTS) {
            JSONObject component = new JSONObject()
                    .put("name", name)
                    .put("enabled", Boolean.toString(enabled.contains(name)));
            JSONArray properties = new JSONArray();
            if ("jdbc".equals(name)) {
                properties.put(new JSONObject()
                        .put("name", "deniedThreads")
                        .put("value", new JSONArray(JDBC_DENIED_THREADS)));
            }
            component.put("properties", properties);
            components.put(component);
        }
        return new JSONObject().put("components", components);
    }

    /** Treats the Gherkin literal {@code null} as "this field must be JSON null / absent". */
    private static boolean matches(JSONObject entry, String field, String expected) {
        String actual = entry.isNull(field) ? null : entry.optString(field, null);
        return "null".equals(expected) ? actual == null : expected.equals(actual);
    }

    private static boolean containsMarker(String appended, String marker) {
        for (String line : appended.split("\\R")) {
            if (line.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    private String appendedSinceMark(String fileName) {
        Object mark = TestContext.get(LOG_MARK_PREFIX + fileName);
        if (mark == null) {
            throw new IllegalStateException("The end of " + fileName + " was never marked — the scenario must "
                    + "mark it before asserting on what was appended.");
        }
        return container().readGatewayLogHistory(fileName).since((ContainerLogHistory.Mark) mark);
    }

    private String appendedSinceControlPlaneMark(String fileName) {
        Object mark = TestContext.get(LOG_MARK_PREFIX + "control-plane::" + fileName);
        if (mark == null) {
            throw new IllegalStateException("The end of the control-plane " + fileName
                    + " was never marked — the scenario must mark it before asserting on what was appended.");
        }
        return container().readControlPlaneLogHistory(fileName).since((ContainerLogHistory.Mark) mark);
    }

    private ApimRuntime container() {
        Object candidate = TestContext.get("blockApimContainer");
        if (!(candidate instanceof ApimRuntime)) {
            throw new IllegalStateException("Block APIM container is not available in the test context");
        }
        return (ApimRuntime) candidate;
    }

    /**
     * The body of the response under assertion, guaranteed 2xx and non-blank (§7). Callers parse it as JSON, so a
     * failed or empty response must fail HERE naming the status — otherwise it surfaces as an opaque
     * JSONException/NPE that says nothing about what actually came back.
     */
    private static String responseBody() {
        Object response = TestContext.get("httpResponse");
        if (response == null) {
            throw new IllegalStateException("No response is in the context to assert against.");
        }
        org.wso2.carbon.automation.test.utils.http.client.HttpResponse httpResponse =
                (org.wso2.carbon.automation.test.utils.http.client.HttpResponse) response;
        Assert.assertTrue(httpResponse.getResponseCode() >= 200 && httpResponse.getResponseCode() < 300
                        && httpResponse.getData() != null && !httpResponse.getData().isBlank(),
                "Expected a 2xx response with a body to assert against, but got: "
                        + httpResponse.getResponseCode() + " / " + httpResponse.getData());
        return httpResponse.getData();
    }
}
