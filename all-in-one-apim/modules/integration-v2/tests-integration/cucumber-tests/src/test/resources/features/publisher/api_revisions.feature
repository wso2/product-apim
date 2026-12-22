@cleanup
Feature: Publisher API Revisions

  Ports the API-revision behavior from the legacy APIRevisionTestCase. Beyond create + deploy (already covered across the suite), this exercises
  listing revisions (all and deployed-only), the rule that a deployed revision cannot be deleted (400 until it
  is undeployed), undeploy, delete, and restoring the API's working copy from a revision. Publisher plane, as a
  least-privilege publisher, in BOTH the super tenant and tenant1.com to prove the revision operations are
  tenant-agnostic. Teardown via the per-scenario cleanup hook.

  It also carries the rest of APIRevisionTestCase: that a restore actually REVERTS the working copy, the gateway
  deployment-acknowledgement counts and the relations between them, the invalid-deployment-descriptor rejections,
  every create/delete/deploy/restore/undeploy negative against an id that names nothing (each pinning its exact
  status and error body — including the create-answers-500 asymmetry), the optional-description create, and that
  deleting an API removes its governance-registry artifact collection.

  @cap:publisher @feat:api-lifecycle @type:regression @legacy:APIRevisionTestCase
  Scenario Outline: Revision CRUD — list, deploy, delete-while-deployed guard, undeploy, delete, restore as <actor>
    Given The system is ready and I have valid publisher access tokens as "<actor>"
    And I have created an api from "artifacts/payloads/create_apim_test_api.json" as "revApiId" and deployed it
    And I copy context value "revisionId" to "initialRevisionId"

    # The legacy test first read the just-created API back before creating revisions. Keep that management-plane
    # read explicit, then create another revision after an API update (the legacy's second POST response assertion
    # accidentally checked the first POST; V2 must assert the actual second request).
    When I retrieve the "apis" resource with id "revApiId"
    Then The API representation for "revApiId" should be readable
    And I put the response payload in context as "revApiFull"
    When I update the "apis" resource "revApiId" and "revApiFull" with configuration type "securityScheme" and value:
      """
      ["oauth_basic_auth_api_key_mandatory", "oauth2", "basic_auth"]
      """
    Then The response status code should be 200
    When I retrieve the "apis" resource with id "revApiId"
    Then The response field "securityScheme" should be exactly the list "oauth_basic_auth_api_key_mandatory,oauth2,basic_auth"

    # Create a second revision and confirm it is listed.
    When I put the following JSON payload in context as "rev2Payload"
    """
    {"description":"second revision"}
    """
    And I make a request to create a revision for "apis" resource "revApiId" with payload "rev2Payload"
    Then The response status code should be 201
    And I extract response field "id" and store it as "rev2Id"
    When I retrieve the revisions of "apis" resource "revApiId"
    Then The revision response should list exactly revision IDs "initialRevisionId,rev2Id"
    And The response should contain "second revision"
    When I retrieve the deployed revisions of "apis" resource "revApiId"
    Then The revision response should list exactly revision IDs "initialRevisionId"

    # Deploy the second revision.
    When I deploy revision "rev2Id" of "apis" resource "revApiId"
    Then The response status code should be 201
    And I wait until "apis" "revApiId" revision is deployed in the gateway
    When I retrieve the deployed revisions of "apis" resource "revApiId"
    Then The revision response should list exactly revision IDs "rev2Id"

    # A deployed revision cannot be deleted (400) — it must be undeployed first.
    When I delete revision "rev2Id" of "apis" resource "revApiId"
    Then The response status code should be 400

    # Undeploy, then the delete succeeds (200).
    When I undeploy revision "rev2Id" of "apis" resource "revApiId"
    Then The response status code should be 201
    When I delete revision "rev2Id" of "apis" resource "revApiId"
    Then The response status code should be 200

    # Restore the API's working copy from a fresh revision.
    When I put the following JSON payload in context as "rev3Payload"
    """
    {"description":"restore source revision"}
    """
    And I make a request to create a revision for "apis" resource "revApiId" with payload "rev3Payload"
    Then The response status code should be 201
    And I extract response field "id" and store it as "rev3Id"
    When I restore revision "rev3Id" of "apis" resource "revApiId"
    Then The response status code should be 201

    Examples:
      | actor                     |
      | publisherUser             |
      | publisherUser@tenant1.com |

  # Wave B-2: deploying a revision to a vhost NOT configured for the target environment is rejected (400).
  # Ports APIRevisionTestCase.testDeployAPIRevisionWithInvalidVhost.
  @cap:publisher @feat:revisions @rule:invalid-vhost @type:negative @legacy:APIRevisionTestCase
  Scenario Outline: Deploying a revision to a vhost not configured for the environment is rejected as <actor>
    Given The system is ready and I have valid publisher access tokens as "<actor>"
    And I have created an api from "artifacts/payloads/create_apim_test_api.json" as "ivApiId" and deployed it
    When I put the following JSON payload in context as "ivRev"
    """
    {"description":"invalid vhost revision"}
    """
    And I make a request to create a revision for "apis" resource "ivApiId" with payload "ivRev"
    Then The response status code should be 201
    When I put the following JSON payload in context as "ivDeploy"
    """
    [{"name":"{{gatewayEnvironment}}","vhost":"ws.wso2.com","displayOnDevportal":true}]
    """
    And I make a request to deploy revision "revisionId" of "apis" resource "ivApiId" with payload "ivDeploy"
    Then The response status code should be 400

    Examples:
      | actor                     |
      | publisherUser             |
      | publisherUser@tenant1.com |

  # A deployed API revision reports gateway deployment-acknowledgement counts. Ports
  # APIRevisionTestCase.testVerifyDeploymentAcknowledgmentCounts, in full: the deploymentInfo entry carries all
  # three counts, the gateway environment name and a deployedTime, and the counts RELATE consistently —
  # liveGatewayCount > 0, deployedGatewayCount > 0 and deployed + failed <= live. Those relations were previously
  # dropped here as ack-timing flakiness, which left the scenario asserting only that two field NAMES appear in
  # the payload: a gateway-notification path broken end to end reports 0/0/0 and would still have passed. The
  # step waits for the ack (legacy slept 5s then retried for ~100s) instead of asserting into the race.
  @cap:publisher @feat:revisions @rule:deployment-ack @type:regression @legacy:APIRevisionTestCase
  Scenario Outline: A deployed API revision reports gateway deployment-acknowledgement counts as <actor>
    Given The system is ready and I have valid publisher access tokens as "<actor>"
    And I have created an api from "artifacts/payloads/create_apim_test_api.json" as "ackApiId" and deployed it
    When I retrieve the deployed revisions of "apis" resource "ackApiId"
    Then The response status code should be 200
    And The response should contain "{{revisionId}}"
    And The deployment info of revision "revisionId" of "apis" resource "ackApiId" should report acknowledged gateway counts

    Examples:
      | actor                     |
      | publisherUser             |
      | publisherUser@tenant1.com |

  # Restoring a revision REVERTS the API's working copy — the whole point of restore, and the half the previous
  # scenario left unasserted (it confirmed only the 201). Ports APIRevisionTestCase.testRestoreAPIRevision: a
  # revision is taken, the working copy is then given an extra security scheme (basic_auth), and after restoring
  # that revision the extra scheme is gone. Both states are pinned as EXACT scheme sets, so the assertion fails
  # in both directions — if the restore stops reverting, and if the update stops applying.
  @cap:publisher @feat:revisions @rule:restore @type:regression @legacy:APIRevisionTestCase
  Scenario Outline: Restoring a revision reverts the API configuration as <actor>
    Given The system is ready and I have valid publisher access tokens as "<actor>"
    And I put JSON payload from file "artifacts/payloads/create_apim_test_api.json" in context as "restoreApiPayload"
    And I create an "apis" resource with payload "restoreApiPayload" as "restoreApiId"
    Then The response status code should be 201
    And The response field "securityScheme" should be exactly the list "oauth_basic_auth_api_key_mandatory,oauth2"

    # Take the revision that holds the pre-change configuration.
    When I put the following JSON payload in context as "restoreSourceRev"
    """
    {"description":"pre-basic-auth revision"}
    """
    And I make a request to create a revision for "apis" resource "restoreApiId" with payload "restoreSourceRev"
    Then The response status code should be 201
    And I extract response field "id" and store it as "restoreSourceRevId"

    # Change the working copy: add basic_auth to the security schemes.
    When I retrieve the "apis" resource with id "restoreApiId"
    Then The response status code should be 200
    And I put the response payload in context as "restoreApiFull"
    When I update the "apis" resource "restoreApiId" and "restoreApiFull" with configuration type "securityScheme" and value:
      """
      ["oauth_basic_auth_api_key_mandatory", "oauth2", "basic_auth"]
      """
    Then The response status code should be 200
    When I retrieve the "apis" resource with id "restoreApiId"
    Then The response field "securityScheme" should be exactly the list "oauth_basic_auth_api_key_mandatory,oauth2,basic_auth"

    # Restore the revision -> the working copy loses basic_auth again.
    When I restore revision "restoreSourceRevId" of "apis" resource "restoreApiId"
    Then The response status code should be 201
    When I retrieve the "apis" resource with id "restoreApiId"
    Then The response status code should be 200
    And The response field "securityScheme" should be exactly the list "oauth_basic_auth_api_key_mandatory,oauth2"

    Examples:
      | actor                     |
      | publisherUser             |
      | publisherUser@tenant1.com |

  # Client certificates (mutual SSL) are copied into every revision. Deleting a client certificate and adding a
  # different certificate under the same alias must not break later revisions: a deleted certificate left in the
  # working copy alongside the re-added one made the revision copy collide on the client certificate table's
  # primary key (HTTP 500). The two certificates have different validity periods, so reading the validity back
  # after the restore proves WHICH certificate the revision captured.
  @cap:publisher @feat:revisions @rule:client-certificates @type:regression
  Scenario Outline: A revision taken after a client certificate is deleted and re-added with the same alias restores the re-added certificate as <actor>
    Given The system is ready and I have valid publisher access tokens as "<actor>"
    And I put JSON payload from file "artifacts/payloads/create_apim_mutualssl_api.json" in context as "reAddCertApiPayload"
    And I create an "apis" resource with payload "reAddCertApiPayload" as "reAddCertApiId"
    Then The response status code should be 201
    When I generate a unique alphanumeric value and store it as "reAddCertAlias"
    And I upload client certificate "artifacts/certs/mutualssl/cert_chain_root.cer" with alias "{{reAddCertAlias}}" and key type "PRODUCTION" to API "reAddCertApiId" for tier "Unlimited"
    Then The response status code should be 201
    When I put the following JSON payload in context as "reAddCertFirstRev"
    """
    {"description":"revision with the original client certificate"}
    """
    And I make a request to create a revision for "apis" resource "reAddCertApiId" with payload "reAddCertFirstRev"
    Then The response status code should be 201

    # Delete the certificate and add a different one under the same alias, then take another revision.
    When I delete client certificate with alias "{{reAddCertAlias}}" and key type "PRODUCTION" from API "reAddCertApiId"
    Then The response status code should be 200
    When I upload client certificate "artifacts/certs/mutualssl/cert_chain_intermediate.cer" with alias "{{reAddCertAlias}}" and key type "PRODUCTION" to API "reAddCertApiId" for tier "Unlimited"
    Then The response status code should be 201
    When I retrieve client certificate with alias "{{reAddCertAlias}}" and key type "PRODUCTION" of API "reAddCertApiId"
    Then The response status code should be 200
    And I extract response field "validity.from" and store it as "reAddedCertFrom"
    And I extract response field "validity.to" and store it as "reAddedCertTo"
    When I put the following JSON payload in context as "reAddCertSecondRev"
    """
    {"description":"revision with the re-added client certificate"}
    """
    And I make a request to create a revision for "apis" resource "reAddCertApiId" with payload "reAddCertSecondRev"
    Then The response status code should be 201
    And I extract response field "id" and store it as "reAddCertSecondRevId"

    # Remove the certificate from the working copy so the restore has to bring it back.
    When I delete client certificate with alias "{{reAddCertAlias}}" and key type "PRODUCTION" from API "reAddCertApiId"
    Then The response status code should be 200

    # Restoring that revision brings back exactly one certificate under the alias: the re-added one.
    When I restore revision "reAddCertSecondRevId" of "apis" resource "reAddCertApiId"
    Then The response status code should be 201
    When I retrieve the "PRODUCTION" client certificates of API "reAddCertApiId" with alias "{{reAddCertAlias}}"
    Then The response status code should be 200
    And The value of response field "count" should be "1"
    When I retrieve client certificate with alias "{{reAddCertAlias}}" and key type "PRODUCTION" of API "reAddCertApiId"
    Then The response status code should be 200
    And The value of response field "validity.from" should be "{{reAddedCertFrom}}"
    And The value of response field "validity.to" should be "{{reAddedCertTo}}"

    Examples:
      | actor                     |
      | publisherUser             |
      | publisherUser@tenant1.com |

  # The counterpart: a deleted client certificate must not be carried into a revision taken after the delete, so
  # restoring that revision removes a certificate added to the working copy afterwards and leaves the API with no
  # certificate under the alias.
  @cap:publisher @feat:revisions @rule:client-certificates @type:regression
  Scenario Outline: A client certificate deleted before a revision is not restored from that revision as <actor>
    Given The system is ready and I have valid publisher access tokens as "<actor>"
    And I put JSON payload from file "artifacts/payloads/create_apim_mutualssl_api.json" in context as "delCertApiPayload"
    And I create an "apis" resource with payload "delCertApiPayload" as "delCertApiId"
    Then The response status code should be 201
    When I generate a unique alphanumeric value and store it as "delCertAlias"
    And I upload client certificate "artifacts/certs/mutualssl/cert_chain_root.cer" with alias "{{delCertAlias}}" and key type "PRODUCTION" to API "delCertApiId" for tier "Unlimited"
    Then The response status code should be 201
    When I put the following JSON payload in context as "delCertFirstRev"
    """
    {"description":"revision with the client certificate"}
    """
    And I make a request to create a revision for "apis" resource "delCertApiId" with payload "delCertFirstRev"
    Then The response status code should be 201
    When I delete client certificate with alias "{{delCertAlias}}" and key type "PRODUCTION" from API "delCertApiId"
    Then The response status code should be 200
    When I put the following JSON payload in context as "delCertSecondRev"
    """
    {"description":"revision after the client certificate was deleted"}
    """
    And I make a request to create a revision for "apis" resource "delCertApiId" with payload "delCertSecondRev"
    Then The response status code should be 201
    And I extract response field "id" and store it as "delCertSecondRevId"

    # Add a certificate to the working copy again so the restore has to remove it.
    When I upload client certificate "artifacts/certs/mutualssl/cert_chain_root.cer" with alias "{{delCertAlias}}" and key type "PRODUCTION" to API "delCertApiId" for tier "Unlimited"
    Then The response status code should be 201
    When I restore revision "delCertSecondRevId" of "apis" resource "delCertApiId"
    Then The response status code should be 201
    When I retrieve the "PRODUCTION" client certificates of API "delCertApiId" with alias "{{delCertAlias}}"
    Then The response status code should be 200
    And The value of response field "count" should be "0"

    Examples:
      | actor                     |
      | publisherUser             |
      | publisherUser@tenant1.com |

  # A client certificate alias is unique within a tenant, including aliases still held by API revisions. Once
  # another API's revision holds the alias, adding it to a second API is rejected up front with 409, instead of
  # being accepted and making that second API's next revision fail.
  @cap:publisher @feat:revisions @rule:client-certificates @type:negative
  Scenario Outline: A client certificate alias held by a revision of another API is rejected with 409 as <actor>
    Given The system is ready and I have valid publisher access tokens as "<actor>"
    And I put JSON payload from file "artifacts/payloads/create_apim_mutualssl_api.json" in context as "aliasHolderApiPayload"
    And I create an "apis" resource with payload "aliasHolderApiPayload" as "aliasHolderApiId"
    Then The response status code should be 201
    When I generate a unique alphanumeric value and store it as "heldCertAlias"
    And I upload client certificate "artifacts/certs/mutualssl/cert_chain_root.cer" with alias "{{heldCertAlias}}" and key type "PRODUCTION" to API "aliasHolderApiId" for tier "Unlimited"
    Then The response status code should be 201
    When I put the following JSON payload in context as "aliasHolderRev"
    """
    {"description":"revision holding the client certificate alias"}
    """
    And I make a request to create a revision for "apis" resource "aliasHolderApiId" with payload "aliasHolderRev"
    Then The response status code should be 201
    When I delete client certificate with alias "{{heldCertAlias}}" and key type "PRODUCTION" from API "aliasHolderApiId"
    Then The response status code should be 200

    When I put JSON payload from file "artifacts/payloads/create_apim_mutualssl_api.json" in context as "aliasClaimerApiPayload"
    And I create an "apis" resource with payload "aliasClaimerApiPayload" as "aliasClaimerApiId"
    Then The response status code should be 201
    When I upload client certificate "artifacts/certs/mutualssl/cert_chain_root.cer" with alias "{{heldCertAlias}}" and key type "PRODUCTION" to API "aliasClaimerApiId" for tier "Unlimited"
    Then The response status code should be 409
    And The response should contain "is already used by a revision of another API or API Product in this tenant"

    Examples:
      | actor                     |
      | publisherUser             |
      | publisherUser@tenant1.com |

  # ---------------------------------------------------------------------------------------------------------
  # Revision operations against an id that names nothing. Ports the nine invalid-id negatives of
  # APIRevisionTestCase (create / delete / deploy / restore / undeploy x invalid API UUID / invalid revision
  # UUID), one scenario per operation so each pins its OWN exact status and error body — a grouped scenario
  # would stop at the first mismatch and leave the rest unpinned. The non-existent ids are minted as random
  # UUIDs (well-formed, so nothing can be rejected on id FORMAT before the lookup happens). Each runs in BOTH
  # tenants as a least-privilege publisher (publisherUser and publisherUser@tenant1.com): the subject is how the
  # management API answers a caller-supplied dangling id in either organization.
  #
  # A PRODUCT ASYMMETRY IS PINNED HERE DELIBERATELY, NOT NORMALISED: revision CREATE against a non-existent API
  # answers 500, while delete / deploy / restore / undeploy against a non-existent API all answer 404. One verb
  # answering a server error to the same class of caller-input mistake that four others answer 404 to is a wart
  # worth catching a future fix to, so each code is asserted exactly as observed, with the error body alongside
  # it (the body is what stops a 500 assertion from passing on an unrelated crash). Never widened to 404 || 500.
  @cap:publisher @feat:revisions @rule:invalid-id @type:negative @legacy:APIRevisionTestCase
  Scenario Outline: Creating a revision for a non-existent API UUID answers 500 as <actor>
    Given The system is ready and I have valid publisher access tokens as "<actor>"
    And I generate a random UUID and store it as "noSuchApiId"
    And I put the following JSON payload in context as "orphanRevPayload"
    """
    {"description":"revision of an api that does not exist"}
    """
    When I attempt to create a revision for "apis" resource "noSuchApiId" with payload "orphanRevPayload"
    Then The response status code should be 500
    And The response should contain "Internal server error"
    And The response should contain "Error while adding new API Revision for API : {{noSuchApiId}}"

    Examples:
      | actor                     |
      | publisherUser             |
      | publisherUser@tenant1.com |

  # The legacy suite also used malformed UUID-like values, distinct from the well-formed UUIDs above which simply
  # name no resource. Keep each operation in its own scenario so a regression in one route cannot skip assertions
  # for the others. Legacy's exact status expectations are retained: malformed API-ID create is 500; the other
  # malformed API-ID and revision-ID operations are 404.
  @cap:publisher @feat:revisions @rule:invalid-id-format @type:negative @legacy:APIRevisionTestCase
  Scenario Outline: Creating a revision with a malformed API UUID answers 500 as <actor>
    Given The system is ready and I have valid publisher access tokens as "<actor>"
    And I put literal value "2C0q51h4-621g-3163-7eip-as246v8x681m" in context as "malformedApiId"
    When I put the following JSON payload in context as "badApiCreateRevisionPayload"
    """
    {"description":"revision with malformed API UUID"}
    """
    And I attempt to create a revision for "apis" resource "malformedApiId" with payload "badApiCreateRevisionPayload"
    Then The response status code should be 500

    Examples:
      | actor                     |
      | publisherUser             |
      | publisherUser@tenant1.com |

  @cap:publisher @feat:revisions @rule:invalid-id-format @type:negative @legacy:APIRevisionTestCase
  Scenario Outline: Deleting a revision with a malformed API UUID answers 404 as <actor>
    Given The system is ready and I have valid publisher access tokens as "<actor>"
    And I put JSON payload from file "artifacts/payloads/create_apim_test_api.json" in context as "badApiDeletePayload"
    And I create an "apis" resource with payload "badApiDeletePayload" as "badApiDeleteId"
    When I put the following JSON payload in context as "badApiDeleteRevisionPayload"
    """
    {"description":"delete route malformed API UUID"}
    """
    And I make a request to create a revision for "apis" resource "badApiDeleteId" with payload "badApiDeleteRevisionPayload"
    Then The response status code should be 201
    And I extract response field "id" and store it as "badApiDeleteRevisionId"
    And I put literal value "2C0q51h4-621g-3163-7eip-as246v8x681m" in context as "malformedApiId"
    When I delete revision "badApiDeleteRevisionId" of "apis" resource "malformedApiId"
    Then The response status code should be 404

    Examples:
      | actor                     |
      | publisherUser             |
      | publisherUser@tenant1.com |

  @cap:publisher @feat:revisions @rule:invalid-id-format @type:negative @legacy:APIRevisionTestCase
  Scenario Outline: Deploying a revision with a malformed API UUID answers 404 as <actor>
    Given The system is ready and I have valid publisher access tokens as "<actor>"
    And I put JSON payload from file "artifacts/payloads/create_apim_test_api.json" in context as "badApiDeployPayload"
    And I create an "apis" resource with payload "badApiDeployPayload" as "badApiDeployId"
    When I put the following JSON payload in context as "badApiDeployRevisionPayload"
    """
    {"description":"deploy route malformed API UUID"}
    """
    And I make a request to create a revision for "apis" resource "badApiDeployId" with payload "badApiDeployRevisionPayload"
    Then The response status code should be 201
    And I extract response field "id" and store it as "badApiDeployRevisionId"
    And I put literal value "2C0q51h4-621g-3163-7eip-as246v8x681m" in context as "malformedApiId"
    When I put the following JSON payload in context as "badApiDeployConfig"
    """
    [{"name":"{{gatewayEnvironment}}","vhost":"localhost","displayOnDevportal":true}]
    """
    And I make a request to deploy revision "badApiDeployRevisionId" of "apis" resource "malformedApiId" with payload "badApiDeployConfig"
    Then The response status code should be 404

    Examples:
      | actor                     |
      | publisherUser             |
      | publisherUser@tenant1.com |

  @cap:publisher @feat:revisions @rule:invalid-id-format @type:negative @legacy:APIRevisionTestCase
  Scenario Outline: Restoring a revision with a malformed API UUID answers 404 as <actor>
    Given The system is ready and I have valid publisher access tokens as "<actor>"
    And I put JSON payload from file "artifacts/payloads/create_apim_test_api.json" in context as "badApiRestorePayload"
    And I create an "apis" resource with payload "badApiRestorePayload" as "badApiRestoreId"
    When I put the following JSON payload in context as "badApiRestoreRevisionPayload"
    """
    {"description":"restore route malformed API UUID"}
    """
    And I make a request to create a revision for "apis" resource "badApiRestoreId" with payload "badApiRestoreRevisionPayload"
    Then The response status code should be 201
    And I extract response field "id" and store it as "badApiRestoreRevisionId"
    And I put literal value "2C0q51h4-621g-3163-7eip-as246v8x681m" in context as "malformedApiId"
    When I restore revision "badApiRestoreRevisionId" of "apis" resource "malformedApiId"
    Then The response status code should be 404

    Examples:
      | actor                     |
      | publisherUser             |
      | publisherUser@tenant1.com |

  @cap:publisher @feat:revisions @rule:invalid-id-format @type:negative @legacy:APIRevisionTestCase
  Scenario Outline: Undeploying a revision with a malformed API UUID answers 404 as <actor>
    Given The system is ready and I have valid publisher access tokens as "<actor>"
    And I put JSON payload from file "artifacts/payloads/create_apim_test_api.json" in context as "badApiUndeployPayload"
    And I create an "apis" resource with payload "badApiUndeployPayload" as "badApiUndeployId"
    When I put the following JSON payload in context as "badApiUndeployRevisionPayload"
    """
    {"description":"undeploy route malformed API UUID"}
    """
    And I make a request to create a revision for "apis" resource "badApiUndeployId" with payload "badApiUndeployRevisionPayload"
    Then The response status code should be 201
    And I extract response field "id" and store it as "badApiUndeployRevisionId"
    And I put literal value "2C0q51h4-621g-3163-7eip-as246v8x681m" in context as "malformedApiId"
    When I put the following JSON payload in context as "badApiUndeployConfig"
    """
    [{"name":"{{gatewayEnvironment}}","vhost":null,"displayOnDevportal":true}]
    """
    And I undeploy revision "badApiUndeployRevisionId" of "apis" resource "malformedApiId" with payload "badApiUndeployConfig"
    Then The response status code should be 404

    Examples:
      | actor                     |
      | publisherUser             |
      | publisherUser@tenant1.com |

  # The legacy invalid-API undeploy request also supplied an invalid deployment descriptor. Keep this combined
  # input case: validating the resource identifier must still yield 404 rather than being masked by descriptor
  # validation. The standalone invalid-environment cases below separately verify the descriptor error itself.
  @cap:publisher @feat:revisions @rule:invalid-deployment-info @type:negative @legacy:APIRevisionTestCase
  Scenario Outline: Undeploying with both a malformed API UUID and unconfigured environment answers 404 as <actor>
    Given The system is ready and I have valid publisher access tokens as "<actor>"
    And I have created an api from "artifacts/payloads/create_apim_test_api.json" as "badApiAndEnvId" and deployed it
    And I put literal value "2C0q51h4-621g-3163-7eip-as246v8x681m" in context as "malformedApiId"
    When I put the following JSON payload in context as "badApiAndEnvUndeployConfig"
    """
    [{"name":"us-region","vhost":"gw.apim.com","displayOnDevportal":true}]
    """
    And I undeploy revision "revisionId" of "apis" resource "malformedApiId" with payload "badApiAndEnvUndeployConfig"
    Then The response status code should be 404

    Examples:
      | actor                     |
      | publisherUser             |
      | publisherUser@tenant1.com |

  @cap:publisher @feat:revisions @rule:invalid-id-format @type:negative @legacy:APIRevisionTestCase
  Scenario Outline: Deleting a revision with a malformed revision UUID answers 404 as <actor>
    Given The system is ready and I have valid publisher access tokens as "<actor>"
    And I put JSON payload from file "artifacts/payloads/create_apim_test_api.json" in context as "badRevisionDeletePayload"
    And I create an "apis" resource with payload "badRevisionDeletePayload" as "badRevisionDeleteId"
    And I put the following JSON payload in context as "badRevisionDeleteCreatePayload"
    """
    {"description":"delete route malformed revision UUID"}
    """
    When I make a request to create a revision for "apis" resource "badRevisionDeleteId" with payload "badRevisionDeleteCreatePayload"
    Then The response status code should be 201
    And I put literal value "4bm28320-l75v-3895-70ks-025294jd85a5" in context as "malformedRevisionId"
    When I delete revision "malformedRevisionId" of "apis" resource "badRevisionDeleteId"
    Then The response status code should be 404

    Examples:
      | actor                     |
      | publisherUser             |
      | publisherUser@tenant1.com |

  @cap:publisher @feat:revisions @rule:invalid-id-format @type:negative @legacy:APIRevisionTestCase
  Scenario Outline: Deploying a revision with a malformed revision UUID answers 404 as <actor>
    Given The system is ready and I have valid publisher access tokens as "<actor>"
    And I put JSON payload from file "artifacts/payloads/create_apim_test_api.json" in context as "badRevisionDeployApiPayload"
    And I create an "apis" resource with payload "badRevisionDeployApiPayload" as "badRevisionDeployApiId"
    And I put the following JSON payload in context as "badRevisionDeployCreatePayload"
    """
    {"description":"deploy route malformed revision UUID"}
    """
    When I make a request to create a revision for "apis" resource "badRevisionDeployApiId" with payload "badRevisionDeployCreatePayload"
    Then The response status code should be 201
    And I put literal value "4bm28320-l75v-3895-70ks-025294jd85a5" in context as "malformedRevisionId"
    When I put the following JSON payload in context as "badRevisionDeployConfig"
    """
    [{"name":"{{gatewayEnvironment}}","vhost":"localhost","displayOnDevportal":true}]
    """
    And I make a request to deploy revision "malformedRevisionId" of "apis" resource "badRevisionDeployApiId" with payload "badRevisionDeployConfig"
    Then The response status code should be 404

    Examples:
      | actor                     |
      | publisherUser             |
      | publisherUser@tenant1.com |

  @cap:publisher @feat:revisions @rule:invalid-id-format @type:negative @legacy:APIRevisionTestCase
  Scenario Outline: Restoring a revision with a malformed revision UUID answers 404 as <actor>
    Given The system is ready and I have valid publisher access tokens as "<actor>"
    And I put JSON payload from file "artifacts/payloads/create_apim_test_api.json" in context as "badRevisionRestoreApiPayload"
    And I create an "apis" resource with payload "badRevisionRestoreApiPayload" as "badRevisionRestoreApiId"
    And I put the following JSON payload in context as "badRevisionRestoreCreatePayload"
    """
    {"description":"restore route malformed revision UUID"}
    """
    When I make a request to create a revision for "apis" resource "badRevisionRestoreApiId" with payload "badRevisionRestoreCreatePayload"
    Then The response status code should be 201
    And I put literal value "4bm28320-l75v-3895-70ks-025294jd85a5" in context as "malformedRevisionId"
    When I restore revision "malformedRevisionId" of "apis" resource "badRevisionRestoreApiId"
    Then The response status code should be 404

    Examples:
      | actor                     |
      | publisherUser             |
      | publisherUser@tenant1.com |

  @cap:publisher @feat:revisions @rule:invalid-id-format @type:negative @legacy:APIRevisionTestCase
  Scenario Outline: Undeploying a revision with a malformed revision UUID answers 404 as <actor>
    Given The system is ready and I have valid publisher access tokens as "<actor>"
    And I put JSON payload from file "artifacts/payloads/create_apim_test_api.json" in context as "badRevisionUndeployApiPayload"
    And I create an "apis" resource with payload "badRevisionUndeployApiPayload" as "badRevisionUndeployApiId"
    And I put the following JSON payload in context as "badRevisionUndeployCreatePayload"
    """
    {"description":"undeploy route malformed revision UUID"}
    """
    When I make a request to create a revision for "apis" resource "badRevisionUndeployApiId" with payload "badRevisionUndeployCreatePayload"
    Then The response status code should be 201
    And I put literal value "4bm28320-l75v-3895-70ks-025294jd85a5" in context as "malformedRevisionId"
    When I put the following JSON payload in context as "badRevisionUndeployConfig"
    """
    [{"name":"{{gatewayEnvironment}}","vhost":null,"displayOnDevportal":true}]
    """
    And I undeploy revision "malformedRevisionId" of "apis" resource "badRevisionUndeployApiId" with payload "badRevisionUndeployConfig"
    Then The response status code should be 404

    Examples:
      | actor                     |
      | publisherUser             |
      | publisherUser@tenant1.com |

  @cap:publisher @feat:revisions @rule:invalid-id @type:negative @legacy:APIRevisionTestCase
  Scenario Outline: Deleting a revision under a non-existent API UUID is rejected with 404 as <actor>
    Given The system is ready and I have valid publisher access tokens as "<actor>"
    And I put JSON payload from file "artifacts/payloads/create_apim_test_api.json" in context as "delNegApiPayload"
    And I create an "apis" resource with payload "delNegApiPayload" as "delNegApiId"
    Then The response status code should be 201
    When I put the following JSON payload in context as "delNegRevPayload"
    """
    {"description":"delete negative source revision"}
    """
    And I make a request to create a revision for "apis" resource "delNegApiId" with payload "delNegRevPayload"
    Then The response status code should be 201
    And I generate a random UUID and store it as "noSuchApiId"
    When I delete revision "revisionId" of "apis" resource "noSuchApiId"
    Then The response status code should be 404
    And The error response should have code "900308" message "API Not Found" and description containing "Requested API with id '{{noSuchApiId}}' not found"

    Examples:
      | actor                     |
      | publisherUser             |
      | publisherUser@tenant1.com |

  @cap:publisher @feat:revisions @rule:invalid-id @type:negative @legacy:APIRevisionTestCase
  Scenario Outline: Deleting a non-existent revision UUID is rejected with 404 as <actor>
    Given The system is ready and I have valid publisher access tokens as "<actor>"
    And I put JSON payload from file "artifacts/payloads/create_apim_test_api.json" in context as "delRevNegApiPayload"
    And I create an "apis" resource with payload "delRevNegApiPayload" as "delRevNegApiId"
    Then The response status code should be 201
    And I generate a random UUID and store it as "noSuchRevisionId"
    When I delete revision "noSuchRevisionId" of "apis" resource "delRevNegApiId"
    Then The response status code should be 404
    And The error response should have code "900347" message "API Revision Not Found" and description containing "Requested API Revision with id {{noSuchRevisionId}} not found"

    Examples:
      | actor                     |
      | publisherUser             |
      | publisherUser@tenant1.com |

  @cap:publisher @feat:revisions @rule:invalid-id @type:negative @legacy:APIRevisionTestCase
  Scenario Outline: Deploying a revision under a non-existent API UUID is rejected with 404 as <actor>
    Given The system is ready and I have valid publisher access tokens as "<actor>"
    And I put JSON payload from file "artifacts/payloads/create_apim_test_api.json" in context as "depNegApiPayload"
    And I create an "apis" resource with payload "depNegApiPayload" as "depNegApiId"
    Then The response status code should be 201
    When I put the following JSON payload in context as "depNegRevPayload"
    """
    {"description":"deploy negative source revision"}
    """
    And I make a request to create a revision for "apis" resource "depNegApiId" with payload "depNegRevPayload"
    Then The response status code should be 201
    And I generate a random UUID and store it as "noSuchApiId"
    When I put the following JSON payload in context as "depNegDeployPayload"
    """
    [{"name":"{{gatewayEnvironment}}","vhost":"localhost","displayOnDevportal":true}]
    """
    And I make a request to deploy revision "revisionId" of "apis" resource "noSuchApiId" with payload "depNegDeployPayload"
    Then The response status code should be 404
    And The error response should have code "900308" message "API Not Found" and description containing "Requested API with id '{{noSuchApiId}}' not found"

    Examples:
      | actor                     |
      | publisherUser             |
      | publisherUser@tenant1.com |

  @cap:publisher @feat:revisions @rule:invalid-id @type:negative @legacy:APIRevisionTestCase
  Scenario Outline: Deploying a non-existent revision UUID is rejected with 404 as <actor>
    Given The system is ready and I have valid publisher access tokens as "<actor>"
    And I put JSON payload from file "artifacts/payloads/create_apim_test_api.json" in context as "depRevNegApiPayload"
    And I create an "apis" resource with payload "depRevNegApiPayload" as "depRevNegApiId"
    Then The response status code should be 201
    And I generate a random UUID and store it as "noSuchRevisionId"
    When I put the following JSON payload in context as "depRevNegDeployPayload"
    """
    [{"name":"{{gatewayEnvironment}}","vhost":"localhost","displayOnDevportal":true}]
    """
    And I make a request to deploy revision "noSuchRevisionId" of "apis" resource "depRevNegApiId" with payload "depRevNegDeployPayload"
    Then The response status code should be 404
    And The error response should have code "900347" message "API Revision Not Found" and description containing "Requested API Revision with id {{noSuchRevisionId}} not found"

    Examples:
      | actor                     |
      | publisherUser             |
      | publisherUser@tenant1.com |

  @cap:publisher @feat:revisions @rule:invalid-id @type:negative @legacy:APIRevisionTestCase
  Scenario Outline: Restoring a revision under a non-existent API UUID is rejected with 404 as <actor>
    Given The system is ready and I have valid publisher access tokens as "<actor>"
    And I put JSON payload from file "artifacts/payloads/create_apim_test_api.json" in context as "resNegApiPayload"
    And I create an "apis" resource with payload "resNegApiPayload" as "resNegApiId"
    Then The response status code should be 201
    When I put the following JSON payload in context as "resNegRevPayload"
    """
    {"description":"restore negative source revision"}
    """
    And I make a request to create a revision for "apis" resource "resNegApiId" with payload "resNegRevPayload"
    Then The response status code should be 201
    And I generate a random UUID and store it as "noSuchApiId"
    When I restore revision "revisionId" of "apis" resource "noSuchApiId"
    Then The response status code should be 404
    And The error response should have code "900308" message "API Not Found" and description containing "Requested API with id '{{noSuchApiId}}' not found"

    Examples:
      | actor                     |
      | publisherUser             |
      | publisherUser@tenant1.com |

  @cap:publisher @feat:revisions @rule:invalid-id @type:negative @legacy:APIRevisionTestCase
  Scenario Outline: Restoring a non-existent revision UUID is rejected with 404 as <actor>
    Given The system is ready and I have valid publisher access tokens as "<actor>"
    And I put JSON payload from file "artifacts/payloads/create_apim_test_api.json" in context as "resRevNegApiPayload"
    And I create an "apis" resource with payload "resRevNegApiPayload" as "resRevNegApiId"
    Then The response status code should be 201
    And I generate a random UUID and store it as "noSuchRevisionId"
    When I restore revision "noSuchRevisionId" of "apis" resource "resRevNegApiId"
    Then The response status code should be 404
    And The error response should have code "900347" message "API Revision Not Found" and description containing "Requested API Revision with id {{noSuchRevisionId}} not found"

    Examples:
      | actor                     |
      | publisherUser             |
      | publisherUser@tenant1.com |

  @cap:publisher @feat:revisions @rule:invalid-id @type:negative @legacy:APIRevisionTestCase
  Scenario Outline: Undeploying a revision under a non-existent API UUID is rejected with 404 as <actor>
    Given The system is ready and I have valid publisher access tokens as "<actor>"
    And I put JSON payload from file "artifacts/payloads/create_apim_test_api.json" in context as "undNegApiPayload"
    And I create an "apis" resource with payload "undNegApiPayload" as "undNegApiId"
    Then The response status code should be 201
    When I put the following JSON payload in context as "undNegRevPayload"
    """
    {"description":"undeploy negative source revision"}
    """
    And I make a request to create a revision for "apis" resource "undNegApiId" with payload "undNegRevPayload"
    Then The response status code should be 201
    And I generate a random UUID and store it as "noSuchApiId"
    When I undeploy revision "revisionId" of "apis" resource "noSuchApiId"
    Then The response status code should be 404
    And The error response should have code "900308" message "API Not Found" and description containing "Requested API with id '{{noSuchApiId}}' not found"

    Examples:
      | actor                     |
      | publisherUser             |
      | publisherUser@tenant1.com |

  @cap:publisher @feat:revisions @rule:invalid-id @type:negative @legacy:APIRevisionTestCase
  Scenario Outline: Undeploying a non-existent revision UUID is rejected with 404 as <actor>
    Given The system is ready and I have valid publisher access tokens as "<actor>"
    And I put JSON payload from file "artifacts/payloads/create_apim_test_api.json" in context as "undRevNegApiPayload"
    And I create an "apis" resource with payload "undRevNegApiPayload" as "undRevNegApiId"
    Then The response status code should be 201
    And I generate a random UUID and store it as "noSuchRevisionId"
    When I undeploy revision "noSuchRevisionId" of "apis" resource "undRevNegApiId"
    Then The response status code should be 404
    And The error response should have code "900347" message "API Revision Not Found" and description containing "Requested API Revision with id {{noSuchRevisionId}} not found"

    Examples:
      | actor                     |
      | publisherUser             |
      | publisherUser@tenant1.com |

  # Deploying to a gateway environment that is NOT CONFIGURED on the server (an unknown environment NAME) is
  # rejected with 400. Ports APIRevisionTestCase.testDeployAPIRevisionWithInvalidDeploymentInfo. This is a
  # different code path from the invalid-vhost negative above, which names a VALID environment and a vhost that
  # environment does not serve — both are kept: the environment lookup fails here, the vhost lookup there.
  @cap:publisher @feat:revisions @rule:invalid-deployment-info @type:negative @legacy:APIRevisionTestCase
  Scenario Outline: Deploying a revision to an unconfigured gateway environment is rejected with 400 as <actor>
    Given The system is ready and I have valid publisher access tokens as "<actor>"
    And I put JSON payload from file "artifacts/payloads/create_apim_test_api.json" in context as "badEnvApiPayload"
    And I create an "apis" resource with payload "badEnvApiPayload" as "badEnvApiId"
    Then The response status code should be 201
    When I put the following JSON payload in context as "badEnvRevPayload"
    """
    {"description":"unconfigured environment revision"}
    """
    And I make a request to create a revision for "apis" resource "badEnvApiId" with payload "badEnvRevPayload"
    Then The response status code should be 201
    When I put the following JSON payload in context as "badEnvDeployPayload"
    """
    [{"name":"us-region","vhost":"gw.apim.com","displayOnDevportal":true}]
    """
    And I make a request to deploy revision "revisionId" of "apis" resource "badEnvApiId" with payload "badEnvDeployPayload"
    Then The response status code should be 400
    And The error response should have code "900504" and message "Invalid Gateway Environment"
    # The message double-quotes the environment name ('name 'us-region''): the product interpolates an
    # already-quoted "name 'us-region'" fragment into a template that quotes it again. Pinned verbatim so a
    # tidy-up of the message is noticed rather than silently changing what callers see.
    And The response should contain "Gateway Environment with name 'name 'us-region'' not found"

    Examples:
      | actor                     |
      | publisherUser             |
      | publisherUser@tenant1.com |

  # The UNDEPLOY counterpart of the scenario above, and the test legacy MEANT to write.
  # APIRevisionTestCase.testUnDeployAPIRevisionWithInvalidDeploymentInfo is named for invalid deployment info,
  # but its body passes a VALID environment together with an invalid revision UUID, making it byte-for-byte
  # equivalent to testUnDeployAPIRevisionWithInvalidRevisionUUID (covered above) — so the invalid-deployment-info
  # case on undeploy has never been exercised by anyone. The duplicate is not ported; this is the intended
  # scenario: a revision that IS deployed to the real environment, asked to undeploy from an environment that
  # does not exist.
  @cap:publisher @feat:revisions @rule:invalid-deployment-info @type:negative @legacy:APIRevisionTestCase
  Scenario Outline: Undeploying a revision from an unconfigured gateway environment is rejected as <actor>
    Given The system is ready and I have valid publisher access tokens as "<actor>"
    And I have created an api from "artifacts/payloads/create_apim_test_api.json" as "badEnvUndApiId" and deployed it
    When I put the following JSON payload in context as "badEnvUndeployPayload"
    """
    [{"name":"us-region","vhost":"gw.apim.com","displayOnDevportal":true}]
    """
    And I undeploy revision "revisionId" of "apis" resource "badEnvUndApiId" with payload "badEnvUndeployPayload"
    Then The response status code should be 400
    And The error response should have code "900504" and message "Invalid Gateway Environment"
    # The message double-quotes the environment name ('name 'us-region''): the product interpolates an
    # already-quoted "name 'us-region'" fragment into a template that quotes it again. Pinned verbatim so a
    # tidy-up of the message is noticed rather than silently changing what callers see.
    And The response should contain "Gateway Environment with name 'name 'us-region'' not found"

    Examples:
      | actor                     |
      | publisherUser             |
      | publisherUser@tenant1.com |

  # A revision POST with NO description is accepted (201) — the omitted-optional-field path. Ports
  # APIRevisionTestCase.testCreateAPIRevisionWithoutDescription; every other revision create in this suite sends
  # a description, so the field being genuinely optional was untested. The created revision is then listed, so
  # this cannot pass on a 201 that recorded nothing.
  @cap:publisher @feat:revisions @rule:optional-fields @type:regression @legacy:APIRevisionTestCase
  Scenario Outline: A revision created without a description is accepted as <actor>
    Given The system is ready and I have valid publisher access tokens as "<actor>"
    And I put JSON payload from file "artifacts/payloads/create_apim_test_api.json" in context as "noDescApiPayload"
    And I create an "apis" resource with payload "noDescApiPayload" as "noDescApiId"
    Then The response status code should be 201
    When I put the following JSON payload in context as "noDescRevPayload"
    """
    {}
    """
    And I attempt to create a revision for "apis" resource "noDescApiId" with payload "noDescRevPayload"
    Then The response status code should be 201
    And I extract response field "id" and store it as "noDescRevId"
    When I retrieve the revisions of "apis" resource "noDescApiId"
    Then The response status code should be 200
    And The response should contain "{{noDescRevId}}"

    Examples:
      | actor                     |
      | publisherUser             |
      | publisherUser@tenant1.com |

  # Deleting an API leaves no trace of it in the governance registry: the collection at
  # /_system/governance/apimgt/applicationdata/apis/<apiId> exists while the API does, and the same path faults
  # with the registry's own "Resource does not exist at path" once the API is deleted. Ports
  # APIRevisionTestCase.testIfTracesOfDeletedApisVisible — a real leak check: RegistryPersistenceImpl.deleteAPI
  # removes that collection in a separate "remove revision directory with UUID" step, so it is exactly the kind
  # of cleanup that can silently regress while the API itself disappears from every REST view.
  #
  # That collection is APIConstants.API_REVISION_LOCATION — it holds the API's REVISION artifacts and is created
  # by the FIRST revision, not by the API create (verified: the path faults right after a bare create), which is
  # why a revision is taken here first. Legacy never noticed because its trace check ran last in a class that had
  # created several revisions. There is no REST view of the registry, so the check goes through the Carbon
  # ResourceAdminService SOAP admin service (the interface legacy's ResourceAdminServiceClient wraps) as the
  # acting actor — hence an admin actor rather than the least-privilege publisher user.
  @cap:publisher @feat:api-lifecycle @rule:registry-traces @type:regression @legacy:APIRevisionTestCase
  Scenario Outline: Deleting an API removes its governance registry artifact as <actor>
    Given The system is ready
    And I have valid access tokens as "<actor>"
    And I put JSON payload from file "artifacts/payloads/create_apim_test_api.json" in context as "traceApiPayload"
    And I create an "apis" resource with payload "traceApiPayload" as "traceApiId"
    Then The response status code should be 201
    When I put the following JSON payload in context as "traceRevPayload"
    """
    {"description":"registry trace revision"}
    """
    And I make a request to create a revision for "apis" resource "traceApiId" with payload "traceRevPayload"
    Then The response status code should be 201
    And The governance registry artifact of API "traceApiId" should exist
    When I delete the "apis" resource with id "traceApiId"
    Then The response status code should be 200
    And The governance registry artifact of API "traceApiId" should no longer exist

    Examples:
      | actor             |
      | admin             |
      | admin@tenant1.com |
