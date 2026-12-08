package io.runcycles.protocol.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import redis.clients.jedis.Jedis;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * cycles-protocol-v0 0.1.25.19, CommitOveragePolicy RESOLUTION: request policy, then the deepest
 * derived scope's budget (in the request's unit) that sets commit_overage_policy, then the
 * tenant's default_commit_overage_policy, then ALLOW_IF_AVAILABLE. Resolved at creation.
 */
@DisplayName("Commit overage policy resolution: request > budget > tenant > ALLOW_IF_AVAILABLE")
class BudgetOveragePolicyResolutionIntegrationTest extends BaseIntegrationTest {

    private static final String TENANT_SCOPE = "tenant:" + TENANT_A;
    private static final String TENANT_BUDGET = "budget:" + TENANT_SCOPE + ":TOKENS";
    private static final String DEV_SCOPE = TENANT_SCOPE + "/workspace:dev";
    private static final Map<String, String> DEV_SUBJECT = Map.of("tenant", TENANT_A, "workspace", "dev");

    private void setBudgetPolicy(String budgetKey, String policy) {
        try (Jedis jedis = jedisPool.getResource()) {
            jedis.hset(budgetKey, "commit_overage_policy", policy);
        }
    }

    private void setTenantDefault(String policy) throws Exception {
        try (Jedis jedis = jedisPool.getResource()) {
            seedTenant(jedis, TENANT_A, policy, null, null, null);
        }
    }

    private String reserveInheriting(Map<String, String> subject) {
        Map<String, Object> body = reservationBodyWithSubject(subject, 100, "TOKENS");
        body.remove("overage_policy");
        ResponseEntity<Map> resp = post("/v1/reservations", API_KEY_SECRET_A, body);
        assertThat(resp.getStatusCode().value()).as("reserve: %s", resp.getBody()).isEqualTo(200);
        return (String) resp.getBody().get("reservation_id");
    }

    private String storedPolicy(String reservationId) {
        return getReservationStateFromRedis(reservationId).get("overage_policy");
    }

    @Test
    void noBudgetPolicyFallsBackToTenantDefaultThenAllowIfAvailable() throws Exception {
        assertThat(storedPolicy(reserveInheriting(Map.of("tenant", TENANT_A)))).isEqualTo("ALLOW_IF_AVAILABLE");
        setTenantDefault("ALLOW_WITH_OVERDRAFT");
        assertThat(storedPolicy(reserveInheriting(Map.of("tenant", TENANT_A)))).isEqualTo("ALLOW_WITH_OVERDRAFT");
    }

    @Test
    void budgetPolicyOverridesTenantDefault() throws Exception {
        setTenantDefault("ALLOW_WITH_OVERDRAFT");
        setBudgetPolicy(TENANT_BUDGET, "REJECT");
        assertThat(storedPolicy(reserveInheriting(Map.of("tenant", TENANT_A)))).isEqualTo("REJECT");
    }

    @Test
    void deepestBudgetThatSetsAPolicyWins() {
        try (Jedis jedis = jedisPool.getResource()) {
            seedScopeBudget(jedis, DEV_SCOPE, "TOKENS", 100_000, 0);
        }
        setBudgetPolicy(TENANT_BUDGET, "ALLOW_WITH_OVERDRAFT");
        // The workspace budget sets nothing yet: the tenant budget's policy applies.
        assertThat(storedPolicy(reserveInheriting(DEV_SUBJECT))).isEqualTo("ALLOW_WITH_OVERDRAFT");
        setBudgetPolicy("budget:" + DEV_SCOPE + ":TOKENS", "REJECT");
        assertThat(storedPolicy(reserveInheriting(DEV_SUBJECT))).isEqualTo("REJECT");
    }

    @Test
    void explicitRequestPolicyWins() {
        setBudgetPolicy(TENANT_BUDGET, "REJECT");
        Map<String, Object> body = reservationBodyWithSubject(Map.of("tenant", TENANT_A), 100, "TOKENS");
        body.put("overage_policy", "ALLOW_IF_AVAILABLE");
        ResponseEntity<Map> resp = post("/v1/reservations", API_KEY_SECRET_A, body);
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        assertThat(storedPolicy((String) resp.getBody().get("reservation_id"))).isEqualTo("ALLOW_IF_AVAILABLE");
    }

    @Test
    void malformedExplicitPoliciesAreRejectedOnBothEndpoints() {
        setBudgetPolicy(TENANT_BUDGET, "REJECT");
        for (Object bad : new Object[] {2, "2", "reject", ""}) {
            Map<String, Object> reserve = reservationBodyWithSubject(Map.of("tenant", TENANT_A), 100, "TOKENS");
            reserve.put("overage_policy", bad);
            ResponseEntity<Map> r = post("/v1/reservations", API_KEY_SECRET_A, reserve);
            assertThat(r.getStatusCode().value()).as("reserve overage_policy=%s: %s", bad, r.getBody()).isEqualTo(400);
            assertThat(r.getBody().get("error")).isEqualTo("INVALID_REQUEST");

            Map<String, Object> event = eventBody(TENANT_A, 10);
            event.put("overage_policy", bad);
            ResponseEntity<Map> e = post("/v1/events", API_KEY_SECRET_A, event);
            assertThat(e.getStatusCode().value()).as("event overage_policy=%s: %s", bad, e.getBody()).isEqualTo(400);
            assertThat(e.getBody().get("error")).isEqualTo("INVALID_REQUEST");
        }
    }

    @Test
    void anExplicitNullPolicyInheritsLikeAnOmittedOne() {
        setBudgetPolicy(TENANT_BUDGET, "REJECT");
        Map<String, Object> body = reservationBodyWithSubject(Map.of("tenant", TENANT_A), 100, "TOKENS");
        body.put("overage_policy", null);
        ResponseEntity<Map> resp = post("/v1/reservations", API_KEY_SECRET_A, body);
        assertThat(resp.getStatusCode().value()).as("body: %s", resp.getBody()).isEqualTo(200);
        assertThat(storedPolicy((String) resp.getBody().get("reservation_id"))).isEqualTo("REJECT");
    }

    @Test
    void budgetsInAnotherUnitAreNotConsulted() {
        try (Jedis jedis = jedisPool.getResource()) {
            seedBudget(jedis, TENANT_A, "USD_MICROCENTS", 1_000_000);
        }
        setBudgetPolicy("budget:" + TENANT_SCOPE + ":USD_MICROCENTS", "REJECT");
        assertThat(storedPolicy(reserveInheriting(Map.of("tenant", TENANT_A)))).isEqualTo("ALLOW_IF_AVAILABLE");
    }

    @Test
    void policyIsResolvedAtCreationAndGovernsTheCommit() {
        setBudgetPolicy(TENANT_BUDGET, "REJECT");
        String rejecting = reserveInheriting(Map.of("tenant", TENANT_A));
        setBudgetPolicy(TENANT_BUDGET, "ALLOW_IF_AVAILABLE");
        String capping = reserveInheriting(Map.of("tenant", TENANT_A));
        try (Jedis jedis = jedisPool.getResource()) {
            jedis.hset(TENANT_BUDGET, "remaining", "0");
        }

        ResponseEntity<Map> rejected = post("/v1/reservations/" + rejecting + "/commit", API_KEY_SECRET_A, commitBody(200));
        assertThat(rejected.getStatusCode().value()).as("body: %s", rejected.getBody()).isEqualTo(409);
        assertThat(rejected.getBody().get("error")).isEqualTo("BUDGET_EXCEEDED");
        assertThat(post("/v1/reservations/" + capping + "/commit", API_KEY_SECRET_A, commitBody(200))
                .getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void anInvalidTenantDefaultIsIgnoredWhenABudgetPolicyWins() throws Exception {
        setTenantDefault("ALLOW_ANYTHING");
        setBudgetPolicy(TENANT_BUDGET, "REJECT");
        assertThat(storedPolicy(reserveInheriting(Map.of("tenant", TENANT_A)))).isEqualTo("REJECT");
    }

    @Test
    void anInvalidTenantDefaultIsRejectedOnlyWhenSelected() throws Exception {
        setTenantDefault("ALLOW_ANYTHING");
        Map<String, Object> body = reservationBodyWithSubject(Map.of("tenant", TENANT_A), 100, "TOKENS");
        body.remove("overage_policy");
        ResponseEntity<Map> resp = post("/v1/reservations", API_KEY_SECRET_A, body);
        assertThat(resp.getStatusCode().value()).as("body: %s", resp.getBody()).isEqualTo(400);
        assertThat(resp.getBody().get("error")).isEqualTo("INVALID_REQUEST");
    }

    @Test
    void aReplayIsServedEvenAfterTheTenantDefaultTurnsInvalid() throws Exception {
        Map<String, Object> body = reservationBodyWithSubject(Map.of("tenant", TENANT_A), 100, "TOKENS");
        body.remove("overage_policy");
        ResponseEntity<Map> first = post("/v1/reservations", API_KEY_SECRET_A, body);
        assertThat(first.getStatusCode().value()).isEqualTo(200);
        setTenantDefault("ALLOW_ANYTHING");
        ResponseEntity<Map> replay = post("/v1/reservations", API_KEY_SECRET_A, body);
        assertThat(replay.getStatusCode().value()).as("body: %s", replay.getBody()).isEqualTo(200);
        assertThat(replay.getBody().get("reservation_id")).isEqualTo(first.getBody().get("reservation_id"));
    }

    private ResponseEntity<String> postEventRaw(Map<String, Object> body) {
        return restTemplate.exchange(baseUrl() + "/v1/events", org.springframework.http.HttpMethod.POST,
                new org.springframework.http.HttpEntity<>(body, headersForTenant(API_KEY_SECRET_A)), String.class);
    }

    private java.util.List<com.fasterxml.jackson.databind.JsonNode> emitted(String eventType) throws Exception {
        java.util.List<com.fasterxml.jackson.databind.JsonNode> found = new java.util.ArrayList<>();
        try (Jedis jedis = jedisPool.getResource()) {
            for (String id : jedis.zrange("events:" + TENANT_A, 0, -1)) {
                String json = jedis.get("event:" + id);
                if (json == null) continue;
                com.fasterxml.jackson.databind.JsonNode node = objectMapper.readTree(json);
                if (eventType.equals(node.path("event_type").asText())) found.add(node);
            }
        }
        return found;
    }

    @Test
    void aSuccessfulEventUsesTheBudgetPolicyEndToEndAndReplaysUnchanged() throws Exception {
        // Tenant default REJECT would return 409; the budget's ALLOW_WITH_OVERDRAFT takes 50 as debt.
        setTenantDefault("REJECT");
        setBudgetPolicy(TENANT_BUDGET, "ALLOW_WITH_OVERDRAFT");
        try (Jedis jedis = jedisPool.getResource()) {
            jedis.hset(TENANT_BUDGET, "remaining", "50");
        }
        Map<String, Object> body = eventBody(TENANT_A, 100);
        ResponseEntity<String> first = postEventRaw(body);
        assertThat(first.getStatusCode().value()).as("body: %s", first.getBody()).isEqualTo(201);
        String eventId = objectMapper.readTree(first.getBody()).get("event_id").asText();
        try (Jedis jedis = jedisPool.getResource()) {
            assertThat(jedis.hget("event:evt_" + eventId, "overage_policy")).isEqualTo("ALLOW_WITH_OVERDRAFT");
            assertThat(jedis.hget(TENANT_BUDGET, "debt")).isEqualTo("50");
        }

        // Emission is asynchronous: the debt event must carry the script-resolved policy.
        java.util.List<com.fasterxml.jackson.databind.JsonNode> debt = java.util.List.of();
        for (int i = 0; i < 50 && debt.isEmpty(); i++) {
            debt = emitted("budget.debt_incurred");
            if (debt.isEmpty()) Thread.sleep(100);
        }
        assertThat(debt).hasSize(1);
        assertThat(debt.get(0).path("data").path("overage_policy").asText()).isEqualTo("ALLOW_WITH_OVERDRAFT");

        setBudgetPolicy(TENANT_BUDGET, "REJECT");
        ResponseEntity<String> replay = postEventRaw(body);
        assertThat(replay.getStatusCode().value()).isEqualTo(201);
        com.fasterxml.jackson.databind.node.ObjectNode original =
                (com.fasterxml.jackson.databind.node.ObjectNode) objectMapper.readTree(first.getBody());
        com.fasterxml.jackson.databind.node.ObjectNode replayed =
                (com.fasterxml.jackson.databind.node.ObjectNode) objectMapper.readTree(replay.getBody());
        original.remove("idempotent_replay");
        replayed.remove("idempotent_replay");
        assertThat(replayed).isEqualTo(original);
        Thread.sleep(500);
        assertThat(emitted("budget.debt_incurred")).hasSize(1);
    }

    @Test
    void nullAndNonStringTenantDefaultsOnBothEndpoints() throws Exception {
        try (Jedis jedis = jedisPool.getResource()) {
            jedis.set("tenant:" + TENANT_A, "{\"tenant_id\":\"" + TENANT_A
                    + "\",\"status\":\"ACTIVE\",\"default_commit_overage_policy\":null}");
        }
        assertThat(storedPolicy(reserveInheriting(Map.of("tenant", TENANT_A)))).isEqualTo("ALLOW_IF_AVAILABLE");
        assertThat(post("/v1/events", API_KEY_SECRET_A, eventBody(TENANT_A, 10)).getStatusCode().value())
                .isEqualTo(201);

        try (Jedis jedis = jedisPool.getResource()) {
            jedis.set("tenant:" + TENANT_A, "{\"tenant_id\":\"" + TENANT_A
                    + "\",\"status\":\"ACTIVE\",\"default_commit_overage_policy\":false}");
        }
        Map<String, Object> reserve = reservationBodyWithSubject(Map.of("tenant", TENANT_A), 100, "TOKENS");
        reserve.remove("overage_policy");
        ResponseEntity<Map> badReserve = post("/v1/reservations", API_KEY_SECRET_A, reserve);
        assertThat(badReserve.getStatusCode().value()).as("body: %s", badReserve.getBody()).isEqualTo(400);
        assertThat(badReserve.getBody().get("error")).isEqualTo("INVALID_REQUEST");
        ResponseEntity<Map> badEvent = post("/v1/events", API_KEY_SECRET_A, eventBody(TENANT_A, 10));
        assertThat(badEvent.getStatusCode().value()).as("body: %s", badEvent.getBody()).isEqualTo(400);
        assertThat(badEvent.getBody().get("error")).isEqualTo("INVALID_REQUEST");
    }

    @Test
    void eventsInheritTheBudgetPolicy() {
        try (Jedis jedis = jedisPool.getResource()) {
            jedis.hset(TENANT_BUDGET, "remaining", "50");
        }
        // No policy anywhere: ALLOW_IF_AVAILABLE caps the charge.
        ResponseEntity<Map> capped = post("/v1/events", API_KEY_SECRET_A, eventBody(TENANT_A, 100));
        assertThat(capped.getStatusCode().value()).as("body: %s", capped.getBody()).isEqualTo(201);

        try (Jedis jedis = jedisPool.getResource()) {
            jedis.hset(TENANT_BUDGET, "remaining", "50");
        }
        setBudgetPolicy(TENANT_BUDGET, "REJECT");
        ResponseEntity<Map> rejected = post("/v1/events", API_KEY_SECRET_A, eventBody(TENANT_A, 100));
        assertThat(rejected.getStatusCode().value()).as("body: %s", rejected.getBody()).isEqualTo(409);
        assertThat(rejected.getBody().get("error")).isEqualTo("BUDGET_EXCEEDED");
    }
}
