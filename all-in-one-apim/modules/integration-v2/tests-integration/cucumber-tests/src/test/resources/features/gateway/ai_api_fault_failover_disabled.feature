@cleanup
Feature: Gateway AI API Fault-Path Failover With The Feature Config Disabled

  Fault-path failover (@cap:gateway @rule:model-fault-failover, see ai_api_invocation.feature) is gated at
  template-build time by TWO independent conditions: a modelFailover policy must be attached to the API, AND
  the server-wide apim.ai.failover_configurations.handle_transport_failures config must be true
  (APIUtil.isFaultFailoverEnabled()). The sibling feature only turns the policy off/on; this block runs with
  the config itself set to false (see the aiFaultFailoverDisabled TOML overlay), so it is the only place that
  exercises that second condition. With the config off, a target endpoint that hangs or resets the connection
  must NOT fail over to the configured fallback model even though a modelFailover policy is attached — the
  same request instead ends in the API's normal fault sequence, exactly as if no policy were configured at all.

  # Mirrors "Fail an AI API over on a <kind> of the target endpoint" in ai_api_invocation.feature, with one
  # variable changed: handle_transport_failures is false for this whole block. A 200 fallback response here
  # would prove the config toggle is not actually honoured.
  @cap:gateway @feat:failover @rule:model-fault-failover @type:regression @dep:admin
  Scenario Outline: A <kind> of the target endpoint does not fail over when handle_transport_failures is disabled as <actor>
    Given The system is ready
    And I have valid access tokens as "<actor>"
    When I create an AI service provider "TestAIService" version "1.0.0" with config "artifacts/payloads/ai/ai-service-provider-config-no-auth.json" and definition "artifacts/payloads/ai/mistral-def.json" as "aiProviderId"
    Then The response status code should be 201
    When I import openapi definition from "artifacts/payloads/ai/mistral-def.json" with additional properties "artifacts/payloads/ai/mistral_no_auth_add_props.json" as "aiApiId"
    Then The response status code should be 201
    When I put the following JSON payload in context as "faultEndpointPayload"
    """
    {"name": "Fault <kind> Endpoint", "deploymentStage": "PRODUCTION", "endpointConfig": {"endpoint_type": "http", "production_endpoints": {"url": "http://nodebackend:3001/jaxrs_basic/services/customers/customerservice/<route>"}}}
    """
    And I add an endpoint to API "aiApiId" with payload "faultEndpointPayload" as "faultEndpointId"
    Then The response status code should be 201
    When I set the primary production endpoint of API "aiApiId" to "faultEndpointId"
    Then The response status code should be 200
    # Attach the SAME modelFailover policy the enabled-config scenario uses — the sole variable this block
    # changes is the server config, not the policy.
    When I put the following JSON payload in context as "configDisabledFailoverConfig"
    """
    {"production":{"targetModel":{"model":"mistral-small-latest","endpointId":"{{faultEndpointId}}","endpointName":"Fault <kind> Endpoint"},"fallbackModels":[{"model":"mistral-large-latest","endpointId":"default_production_endpoint","endpointName":"Default Production Endpoint"}]},"sandbox":{"targetModel":{},"fallbackModels":[]},"requestTimeout":"<requestTimeout>","suspendDuration":"0"}
    """
    And I apply the AI mediation policy "modelFailover" with parameter "failoverConfigs" value "configDisabledFailoverConfig" to API "aiApiId"
    Then The response status code should be 200
    When I deploy the API with id "aiApiId"
    And the "apis" resource "aiApiId" should be live on the gateway, redeploying if propagation is lost
    When I publish the "apis" resource with id "aiApiId"
    Then The lifecycle status of API "aiApiId" should be "Published"
    When I retrieve the "apis" resource with id "aiApiId"
    And I extract response field "context" and store it as "aiContext"
    When I have set up application with keys, subscribed to API "aiApiId" with plan "Unlimited", and obtained access token for "aiSubId"
    Then The response status code should be 200
    And I put JSON payload from file "artifacts/payloads/ai/mistral-payload.json" in context as "mistralPayload"
    # With handle_transport_failures off, the policy is never wired to an onError/fault sequence, so the
    # failure goes straight to the API's own fault handling — 500 with the TARGET's own error code, never the
    # fallback's 200 response.
    When I invoke the API at gateway context "{{aiContext}}/1.0.0/v1/chat/completions" with method "POST" using access token "generatedAccessToken" and payload "mistralPayload" until response status code becomes 500 within 120 seconds
    Then The response status code should be 500
    And The response should contain "<errorCode>"

    Examples:
      | actor             | kind    | route                           | requestTimeout | errorCode |
      | admin             | timeout | fault-failover-target-timeout   | 5              | 101504    |
      | admin@tenant1.com | timeout | fault-failover-target-timeout   | 5              | 101504    |
      | admin             | reset   | fault-failover-target-reset     | 30             | 101508    |
      | admin@tenant1.com | reset   | fault-failover-target-reset     | 30             | 101508    |
