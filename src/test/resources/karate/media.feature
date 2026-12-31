Feature: Media microservice files and moderation queue RBAC verification

  Background:
    * url baseUrl

  Scenario: Unauthenticated media calls fail and moderation queue guards residents
    * configure headers = null
    Given path '/api/media/admin/moderation/queue'
    When method GET
    Then match [401, 403] contains responseStatus

    Given path '/api/media/admin/moderation/queue'
    And header Authorization = 'Bearer ' + residentToken
    When method GET
    Then status 403

    Given path '/api/media/admin/moderation/queue'
    And header Authorization = 'Bearer ' + adminToken
    When method GET
    Then status 200
