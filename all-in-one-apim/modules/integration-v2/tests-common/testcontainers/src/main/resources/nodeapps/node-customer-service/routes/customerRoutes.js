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

 const express = require('express');
const router = express.Router();
const Customer = require('../models/customer');

let customers = {};
let currentId = 123;
const timeoutProbeCompletions = new Map();

// Initialize with one customer
//customers[currentId] = new Customer(currentId, 'John');
const names = ['John', 'Alice', 'Bob', 'John', 'Alice', 'Bob'];

for (let i = 0; i < names.length; i++) {
    const id = currentId + i;  // 123, 124, 125
    customers[id] = new Customer(id, names[i]);
}

// A bounded delayed response for the APIMANAGER-4312 timeout regression. The test's caller times out first;
// this status route lets it wait until the upstream response path has completed before API cleanup begins.
router.get('/timeout-probe/:requestId/status', (req, res) => {
  const completed = timeoutProbeCompletions.get(req.params.requestId) === true;
  if (completed) {
    timeoutProbeCompletions.delete(req.params.requestId);
  }
  res.status(200).json({ requestId: req.params.requestId, completed });
});

router.get('/timeout-probe/:requestId', (req, res) => {
  const requestId = req.params.requestId;
  timeoutProbeCompletions.set(requestId, false);
  setTimeout(() => {
    timeoutProbeCompletions.set(requestId, true);
    // The caller normally times out first and closes the connection; res.destroyed (not res.writable, which stays
    // true) is what tells a disconnected client apart.
    if (!res.destroyed && !res.writableEnded) {
      res.status(200).json({ requestId, completed: true });
    }
    // Drop abandoned probes too, so a failed scenario cannot grow the shared fixture's state indefinitely.
    setTimeout(() => timeoutProbeCompletions.delete(requestId), 60000).unref();
  }, 5000);
});

// GET /customers/{id}/
router.get('/customers/:id', (req, res) => {
  const id = parseInt(req.params.id);
  console.log(`----invoking getCustomer, Customer id is: ${id}`);
  const customer = customers[id];
  if (customer) {
    const accept = req.get('Accept') || '';
    if (accept.split(',').some((mediaType) => mediaType.trim().toLowerCase() === 'application/xml')) {
      return res.set('Content-Type', 'application/xml; charset=UTF-8')
        .send(`<Customer><id>${customer.id}</id><name>${customer.name}</name></Customer>`);
    }
    if (accept.split(',').some((mediaType) => mediaType.trim().toLowerCase() === 'text/xml')) {
      return res.type('text/xml').send(`<Customer><id>${customer.id}</id><name>${customer.name}</name></Customer>`);
    }
    res.json(customer);
  } else {
    res.status(404).send('Customer not found');
  }
});

// /resource/ — XML response for the operation-policy parity API's second operation. Keeping the fixture's
// content type explicit reproduces the legacy JAX-RS backend contract used by OperationPolicyTestCase.
router.get('/resource/', (req, res) => {
  return res.set('Content-Type', 'application/xml; charset=UTF-8')
    .send('<resource><status>ok</status></resource>');
});

// GET /sec/
// Echoes the Authorization header the gateway forwarded, so an endpoint-security test can assert on the
// credential the backend actually received. When NO header arrives, emit an explicit marker rather than an
// empty body: the "no credential was injected" direction is otherwise unassertable, because a
// should-not-contain check against an empty body passes even when the request never reached this route at
// all (wrong endpoint, suspended endpoint, 404 body). The marker makes absence a POSITIVE observation.
// Keep it free of the substring "Basic" and of any base64 the tests assert on.
router.get('/sec', (req, res) => {
  const authHeader = req.header('Authorization');
  console.log(`----invoking getSec: ${authHeader}`);
  res.type('text/plain').send(authHeader || 'no-authorization-header-received');
});

// GET /check-header/
router.get('/check-header', (req, res) => {
  const headerValue = req.header('x-request-header');
  console.log(`----invoking check-header, received: ${headerValue}`);

  if (headerValue === 'x-req-value') {
    res.status(200).json({ message: 'Valid header received' });
  } else {
    res.status(400).json({ error: 'Missing or invalid x-request-header' });
  }
});

// GET /message-type is a message-formatter probe for the legacy messageType sequence parity scenario. The gateway
// must send the configured JSON message type to this backend; return the legacy 202 Accepted contract only when
// that header arrives, so a missing/wrong Axis2 messageType cannot pass as a successful invocation.
router.get('/message-type', (req, res) => {
  const receivedType = (req.header('content-type') || '').split(';', 1)[0].trim().toLowerCase();
  if (receivedType === 'application/json') {
    return res.status(202).type('text/plain').send('Accepted');
  }
  return res.status(415).type('text/plain').send(`Expected application/json, received ${receivedType || '<none>'}`);
});

// GET /handler/
router.get('/handler', (req, res) => {
  const header = req.header('Iwasat');
  console.log(`----invoking handler handler handler`);
  res.type('text/plain').send(header || '');
});

// GET /hello
router.get('/hello', (req, res) => {
  console.log('----invoking hello');
  res.type('text/plain').send('Hello World');
});

// PUT /customers/
router.put('/customers', (req, res) => {
  console.log(`----invoking updateCustomer`);
  const customer = JSON.parse(req.body);
  if (customers[customer.id]) {
    customers[customer.id] = customer;
    res.status(200).send();
  } else {
    res.status(304).send();
  }
});

// POST /customers/
router.post('/customers', (req, res) => {
  console.log(`----invoking addCustomer`);
  const customer = JSON.parse(req.body);
  customer.id = ++currentId;
  customers[customer.id] = customer;
  res.status(200).json(customer);
});

// POST /customers/name/
router.post('/customers/name', (req, res) => {
  const id = req.body;
  console.log(`----invoking getCustomerName, Customer id is: ${id}`);
  res.type('text/plain').send('Tom');
});

// DELETE /customers/{id}/
router.delete('/customers/:id', (req, res) => {
  const id = parseInt(req.params.id);
  console.log(`----invoking deleteCustomer, Customer id is: ${id}`);
  if (customers[id]) {
    delete customers[id];
    res.status(200).send();
  } else {
    res.status(304).send();
  }
});

// GET /echo/... — wildcard echo: returns the raw sub-path it received (any number of segments), echoing
// req.originalUrl. Used to verify the gateway forwards an encoded URI path segment to the backend when the API
// uses a uri-template resource + a {uri.var.x} templated endpoint (which double-appends: /echo/sub<val>/<val>,
// as the legacy Synapse backend expected). Scoped to /echo so it does not mask other routes.
router.get('/echo/*', (req, res) => {
  console.log(`----invoking echo, received: ${req.originalUrl}`);
  res.status(200).json({ received: req.originalUrl });
});

// /verb-echo/... — any verb: returns the HTTP method and the raw path (req.originalUrl) the backend received, so a
// test can assert the gateway forwarded both unchanged. Scoped to /verb-echo so it does not mask other routes.
router.all('/verb-echo/*', (req, res) => {
  console.log(`----invoking verb-echo, received: ${req.method} ${req.originalUrl}`);
  res.status(200).json({ method: req.method, path: req.originalUrl });
});

// /reflect-headers — reflects the request headers the backend received back in the response body, so a
// test can assert on headers the gateway injects towards the backend (e.g. the X-JWT-Assertion backend JWT
// carrying application-attribute claims). The legacy ApplicationAttributesTestCase used a header-echoing
// backend (jwt_backend) for exactly this. Scoped to /reflect-headers so it does not mask other routes.
//
// router.all (was router.get) so a POST-with-body can be observed too: the FORCE_HTTP_CONTENT_LENGTH
// regression needs the ENTITY headers (content-length / transfer-encoding) of a request that carries a body,
// and no other route in this tree echoes headers. Parsers only read the entity; they never touch req.headers,
// so the reflected header map is exactly what arrived. The route-level catch-all text parser covers any
// content-type the app-level parsers miss; application/json is already consumed by the app-level
// bodyParser.json(), which leaves req.body as a parsed OBJECT, so that case is re-serialised (same as
// /reflect-body does). `body` is added ONLY when an entity actually arrived — a bodyless request leaves
// req.body as {} — so existing header and body reflection behavior remains unchanged for bodyless GET requests.
router.all('/reflect-headers', express.text({ type: () => true }), (req, res) => {
  const body = typeof req.body === 'string'
    ? req.body
    : (req.body && Object.keys(req.body).length > 0 ? JSON.stringify(req.body) : '');
  // req.headers combines duplicate values and loses their wire order. Keep rawHeaders as an alternating
  // name/value array too, so gateway tests can verify backend-observed duplicate-header ordering.
  const reflected = { headers: req.headers, rawHeaders: req.rawHeaders };
  if (body.length > 0) {
    reflected.body = body;
  }
  res.status(200).json(reflected);
});

// POST /reflect-body — echoes the raw request body the backend received straight back in the response, so a
// test can assert on a gateway request-flow transformation (e.g. the jsonToXML operation policy converting a
// JSON request body to XML — content-type application/xml — before it reaches the backend). A route-level
// catch-all text parser captures the raw body for ANY content-type (the app-level parsers only cover
// text/plain, text/xml and json, so application/xml would otherwise arrive unparsed as {}). Scoped to
// /reflect-body so it does not mask other routes.
router.all('/reflect-body', express.text({ type: () => true }), (req, res) => {
  const body = typeof req.body === 'string' ? req.body : JSON.stringify(req.body);
  res.status(200).send(body);
});

// PATCH / — exercises a gateway API operation mapped to /* when the invocation has no resource suffix. The legacy
// HttpPATCHSupportTestCase targets the API root; this route gives that request a deterministic body-echo response
// without adding a catch-all that could mask unrelated missing backend routes.
router.patch('/', express.text({ type: () => true }), (req, res) => {
  const body = typeof req.body === 'string' ? req.body : JSON.stringify(req.body);
  res.status(200).send(body);
});

// /reflect-body-text — echoes the raw request body as text/plain whatever it was sent as. A gateway xmlToJson
// RESPONSE policy wraps a text payload as {"text": "..."}, so a request policy's output survives the response
// policy verbatim inside that wrapper; with an XML- or JSON-typed echo the two conversions cancel out.
router.all('/reflect-body-text', express.text({ type: () => true }), (req, res) => {
  const body = typeof req.body === 'string' ? req.body : JSON.stringify(req.body);
  res.status(200).type('text/plain').send(body);
});

// POST /reflect-body-typed — like /reflect-body, but echoes the body back with the SAME Content-Type it
// received, so an XML request body comes back as an XML RESPONSE. That is what a gateway RESPONSE-flow
// transformation policy (xmlToJson) needs to act on: /reflect-body answers as text/html, which the gateway's
// message builder does not treat as XML. Kept as a separate route so the existing /reflect-body consumers
// (request-flow policies, post-body, patch/head) are unaffected.
//
// No existing backend was usable: this is the only XML-typed REST response in the tree. soap-stub (3019) does
// return text/xml, but only a STATIC namespaced SOAP envelope — it cannot echo, so a response-flow assertion
// against it could not tie the output to the input, and namespace-prefixed element-to-JSON key conversion is
// not a behaviour worth pinning here. An echo that preserves Content-Type is a general fixture rather than a
// single-test hack, so it lives here alongside /reflect-body.
router.all('/reflect-body-typed', express.text({ type: () => true }), (req, res) => {
  const body = typeof req.body === 'string' ? req.body : JSON.stringify(req.body);
  const contentType = req.headers['content-type'];
  console.log(`----invoking reflect-body-typed, content-type: ${contentType}`);
  if (contentType) {
    res.type(contentType);
  }
  res.status(200).send(body);
});

// ANY /reflect-body-sensitive — like /reflect-body-typed, but ALSO emits the response headers the Moesif
// analytics tests need on the way back: a Set-Cookie (which carbon-apimgt#13956 must strip from the published
// analytics event unconditionally) and an X-Account-Number (which [apim.analytics.mask] response_headers must
// replace with *****). Both assertions need a header the BACKEND set, not one the gateway injects, and both
// need the echoed body in the same call so one invocation drives the request-body, response-body and
// header-redaction assertions together.
//
// duplicate-header-backend (3005) already sends Set-Cookie, but only on a bare GET / with no body echo, so it
// could not carry the body half; keeping this beside the reflect family means one API and one backend port for
// the whole analytics feature. The cookie value is obvious filler — nothing asserts on it, only on its ABSENCE
// from the published event.
// verify keeps the exact bytes for the content types server.js's global parsers do not claim; the global ones keep
// them the same way, so req.rawBody is set for every request that carried a body.
const keepRawBody = (req, res, buf) => { req.rawBody = buf; };
router.all('/reflect-body-sensitive', express.text({ type: () => true, verify: keepRawBody }), (req, res) => {
  const body = typeof req.body === 'string' ? req.body : JSON.stringify(req.body);
  const contentType = req.headers['content-type'];
  console.log(`----invoking reflect-body-sensitive, content-type: ${contentType}`);
  if (contentType) {
    res.type(contentType);
  }
  res.append('Set-Cookie', 'analyticsSession=must-never-reach-moesif');
  res.set('X-Account-Number', '4111-1111-1111-1111');
  res.set('X-Backend-Marker', 'reflect-body-sensitive');
  // WHAT THE BACKEND RECEIVED, REPORTED IN HEADERS. A test proving the gateway forwarded the body intact cannot
  // read the ECHOED BODY to do it: analytics body capture can rebuild and re-serialize the message on the response
  // leg too, so the echoed body cannot isolate the request leg — comparing it to the request cannot distinguish
  // "the request was altered" from "the response was". Response HEADERS are not touched by the message builder, so
  // these two are the sound observation of the REQUEST leg. They are computed from the RAW bytes, not from `body`:
  // a JSON body arrives already parsed, and re-serializing it can change whitespace and key order.
  const received = req.rawBody || Buffer.alloc(0);
  res.set('X-Received-Bytes', String(received.length));
  res.set('X-Received-Sha256', require('crypto').createHash('sha256').update(received).digest('hex'));
  res.status(200).send(body);
});

// --- Petstore routes for the gateway schema-validation tests (SchemaValidationTestCase) ---
// The gateway validates requests/responses against the imported petstore OpenAPI when the API has
// enableSchemaValidation=true. These routes return schema-shaped bodies so the SAME resources drive both
// the pass and the response-validation-fail outcomes. Request-validation failures (malformed body / missing
// required header) are rejected at the gateway BEFORE reaching the backend, so they need no branch here.

// GET /pets → a schema-valid Pets array. The gateway rejects the call earlier if the required X-Request-ID
// header is absent; when present, this valid array passes response validation → 200.
router.get('/pets', (req, res) => {
  res.status(200).json([{ id: 1, name: 'max' }]);
});

// POST /pets → a schema-valid Pet (id + name). A schema-valid request body therefore yields 200; an invalid
// body (missing required name) is rejected at the gateway before it reaches here.
router.post('/pets', (req, res) => {
  res.status(200).json({ id: 1, name: 'max' });
});

// GET /pets/:petId → branch on isAvailable so one resource covers both response-validation outcomes: with the
// query param it returns a schema-valid Pet (id+name → 200); without it returns a body missing the required
// `id`, so the gateway's RESPONSE schema validation fails (→ 500). Mirrors the petstore backend the legacy
// SchemaValidationTestCase drove.
router.get('/pets/:petId', (req, res) => {
  if (req.query.isAvailable !== undefined) {
    res.status(200).json({ id: parseInt(req.params.petId) || 1, name: 'max' });
  } else {
    res.status(200).json({ name: 'max' });
  }
});

// GET /pet/findByStatus → unsecured resource (x-auth-type None in the OAS). The negative case calls it without
// the required `status` query param, so the gateway rejects it before the backend; this valid array covers the
// (unused) valid path for completeness.
router.get('/pet/findByStatus', (req, res) => {
  res.status(200).json([{ id: 1, name: 'max' }]);
});

// --- Mock LLM (Mistral-style) endpoint for the gateway AI-API invocation tests (AIAPITestCase) ---
// An AI API's backend endpoint points here; the gateway proxies POST /chat/completions to it. Returns a
// Mistral-shaped chat-completion response (200) including the token-usage fields the AI provider extracts
// ($.model, $.usage.*). Mounted under /no-auth (the unsecured AI API's backend path) so the gateway-appended
// resource /v1/chat/completions resolves to /no-auth/v1/chat/completions.
function chatCompletion(req, res) {
  console.log('----invoking mock LLM chat/completions');
  const model = (req.body && req.body.model) ? req.body.model : 'mistral-small-latest';
  const content = `Determining the "most renowned" French painter can be subjective and depends on personal preferences, as France has produced many influential and famous artists. However, some of the most celebrated French painters include:\n\n1. **Claude Monet**: Often considered one of the most famous French painters, Monet is a founder of French Impressionist painting. His works, such as "Impression, Sunrise" and the "Water Lilies" series, are iconic.\n\n2. **Pierre-Auguste Renoir**: Another leading figure of the Impressionist movement, Renoir is known for his vibrant and sensual paintings, like "Luncheon of the Boating Party."\n\n3. **Paul Cézanne**: Often referred to as the "father of modern art," Cézanne's work bridged the gap between Impressionism and the modern art movements of the 20th century. His paintings, such as "The Card Players," are highly influential.\n\n4. **Henri Matisse**: A leading figure of the Fauvist movement, Matisse is celebrated for his use of color and innovative style. Works like "The Dance" and "The Green Stripe" are among his most famous.\n\n5. **Edgar Degas**: Known for his works in painting, sculpture, printmaking, and drawing, Degas is particularly renowned for his depictions of dancers, such as "The Dance Class."\n\nEach of these artists has made significant contributions to the world of art, and their renown can vary based on different criteria and personal tastes.`;
  res.status(200).json({
    id: 'f821a1dd4df2492382ec9676b59ddcd3',
    object: 'chat.completion',
    created: 1727259070,
    model: model,
    choices: [
      {
        index: 0,
        message: { role: 'assistant', content: content, tool_calls: null },
        finish_reason: 'stop',
        logprobs: null
      }
    ],
    usage: { prompt_tokens: 12, total_tokens: 358, completion_tokens: 346 }
  });
}
router.post('/no-auth/v1/chat/completions', chatCompletion);
router.post('/v1/chat/completions', chatCompletion);

// Secured AI backend: requires the Authorization header the AI service provider injects on the backend leg
// (the provider's authenticationConfiguration is apikey/header "Authorization"; the API's endpoint_security
// carries the credential "Bearer 123"). A 200 through the gateway therefore PROVES APIM injected the configured
// backend credential — without it the backend rejects with 401. Mounted under /with-auth (the secured AI API's
// backend path), so the gateway-appended /v1/chat/completions resolves to /with-auth/v1/chat/completions.
function securedChatCompletion(req, res) {
  const auth = req.header('Authorization');
  if (auth !== 'Bearer 123') {
    console.log('----secured mock LLM rejected: Authorization header not injected (got: ' + auth + ')');
    return res.status(401).json({ error: 'unauthorized: backend credential not injected by the gateway' });
  }
  console.log('----secured mock LLM: Authorization header present, returning chat/completions');
  return chatCompletion(req, res);
}
router.post('/with-auth/v1/chat/completions', securedChatCompletion);

// Always-failing AI backend route — the FAILOVER TARGET for the modelFailover policy test. Returns 429 (the
// exact signal the legacy WireMock failover stub returned) so the gateway's failover policy abandons the target
// model/endpoint and retries the fallback model on the default (echoing) endpoint. A fallback-model response
// therefore PROVES failover kicked in.
router.post('/failover-target/v1/chat/completions', (req, res) => {
  console.log('----failover-target route hit → returning 429 to trigger failover');
  res.status(429).json({ error: 'model endpoint rate-limited (failover target)' });
});

// Replies only after 60 s, far past the 5 s policy timeout, to simulate a hang. It does reply in the end, so
// the sockets that repeated polling opens are closed instead of piling up on the shared node backend.
router.post('/fault-failover-target-timeout/v1/chat/completions', (req, res) => {
  console.log('----fault-failover-target-timeout route hit → hanging for 60 s');
  const timer = setTimeout(() => res.status(504).end(), 60000);
  // res 'close' fires when the response ends or the client disconnects. (req 'close' fires as soon as the body is read
  // on Node 16+, which would cancel the timer straight away.)
  res.on('close', () => clearTimeout(timer));
});

// Destroys the connection before replying, to simulate a connection reset.
router.post('/fault-failover-target-reset/v1/chat/completions', (req, res) => {
  console.log('----fault-failover-target-reset route hit → resetting connection');
  req.socket.destroy();
});

// --- Mock Gemini generateContent endpoint (GeminiAPIUnlimitedTierDisabledTestCase) ---
// An AIAPI bound to the SHIPPED "Gemini" 1.1.0 provider is imported from that provider's own OpenAPI
// definition, whose resource template is /v1beta/models/{model}:generateContent. Its backend points at
// /gemini here, so the gateway-appended resource resolves to
// /gemini/v1beta/models/gemini-1.5-flash:generateContent — hence a `:model` segment (express matches any
// non-slash run, including the ":generateContent" suffix). The body is Gemini-shaped, not Mistral-shaped:
// the Gemini 1.1.0 provider reads its token metadata from $.usageMetadata.{promptTokenCount,
// candidatesTokenCount, totalTokenCount}, which the /v1/chat/completions mock's $.usage.* does not provide.
// The response is a fixed document (no echoing of the request) because the test asserts the WHOLE body
// against the same fixture, exactly as the legacy WireMock stub + gemini-response.json comparison did.
router.post('/gemini/v1beta/models/:model', (req, res) => {
  console.log('----invoking mock Gemini generateContent for model ' + req.params.model);
  const geminiResponse = {
    candidates: [
      {
        content: {
          parts: [
            { text: 'The most renowned French painter is generally considered to be Claude Monet (1840-1926). He was a founder of French Impressionist painting and one of the most prolific and influential artists of the movement. His famous works include \'Water Lilies,\' \'Impression, Sunrise,\' and \'Woman with a Parasol.\' His innovative approach to capturing light and atmosphere revolutionized the art world and influenced countless artists who followed.' }
          ],
          role: 'model'
        },
        finishReason: 'STOP',
        index: 0,
        safetyRatings: [
          { category: 'HARM_CATEGORY_SEXUALLY_EXPLICIT', probability: 'NEGLIGIBLE' },
          { category: 'HARM_CATEGORY_HATE_SPEECH', probability: 'NEGLIGIBLE' },
          { category: 'HARM_CATEGORY_HARASSMENT', probability: 'NEGLIGIBLE' },
          { category: 'HARM_CATEGORY_DANGEROUS_CONTENT', probability: 'NEGLIGIBLE' }
        ]
      }
    ],
    usageMetadata: { promptTokenCount: 10, candidatesTokenCount: 89, totalTokenCount: 99 }
  };
  // Serialize deterministically to the exact fixture format (two-space indentation and terminal newline),
  // retaining both semantic JSON checks and legacy's raw response-string comparison.
  res.status(200).type('application/json').send(JSON.stringify(geminiResponse, null, 2) + '\n');
});

// GET /location-abs — responds with an ABSOLUTE Location header (host + /abc/domain). Verifies the gateway
// forwards the backend Location header without inserting a doubled slash (LocationHeaderTestCase).
router.get('/location-abs', (req, res) => {
  res.set('Location', 'http://localhost/abc/domain');
  res.status(200).send('ok');
});

// GET /location-rel — responds with a RELATIVE Location header (/abc/domain). Verifies the gateway preserves a
// relative Location header (RelativeUrlLocationHeaderTestCase).
router.get('/location-rel', (req, res) => {
  res.set('Location', '/abc/domain');
  res.status(200).send('ok');
});

module.exports = router;
