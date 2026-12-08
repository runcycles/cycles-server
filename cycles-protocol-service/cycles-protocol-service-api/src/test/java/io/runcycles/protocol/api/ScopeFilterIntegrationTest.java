package io.runcycles.protocol.api;

import io.runcycles.protocol.model.auth.ApiKey;
import io.runcycles.protocol.model.auth.ApiKeyStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mindrot.jbcrypt.BCrypt;
import org.springframework.http.ResponseEntity;
import redis.clients.jedis.Jedis;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * cycles-protocol-v0 0.1.25.17 — API key scope_filter is enforced on the runtime plane.
 * A key restricted to workspace:dev must not touch workspace:prod of the same tenant.
 */
@DisplayName("API key scope_filter enforcement (runtime)")
class ScopeFilterIntegrationTest extends BaseIntegrationTest {

    private static final String DEV_KEY = "cyc_testdev1234567890abcd";
    private static final String AGENT_KEY = "cyc_testagt1234567890abcd";
    private static final String DEV = "tenant:" + TENANT_A + "/workspace:dev";
    private static final String PROD = "tenant:" + TENANT_A + "/workspace:prod";

    @BeforeEach
    void seedScopedKeys() throws Exception {
        try (Jedis jedis = jedisPool.getResource()) {
            seedScopedKey(jedis, "key-dev", DEV_KEY, List.of("workspace:dev"));
            seedScopedKey(jedis, "key-agent", AGENT_KEY, List.of("agent:*"));
            seedScopeBudget(jedis, DEV, "TOKENS", 100_000, 0);
            seedScopeBudget(jedis, PROD, "TOKENS", 100_000, 0);
        }
    }

    private void seedScopedKey(Jedis jedis, String keyId, String secret, List<String> scopeFilter) throws Exception {
        String prefix = secret.substring(0, 14);
        ApiKey apiKey = ApiKey.builder()
                .keyId(keyId)
                .tenantId(TENANT_A)
                .keyPrefix(prefix)
                .keyHash(BCrypt.hashpw(secret, BCrypt.gensalt()))
                .name("scoped " + keyId)
                .status(ApiKeyStatus.ACTIVE)
                .permissions(List.of("reservations:create", "reservations:commit", "reservations:release",
                        "reservations:extend", "reservations:list", "balances:read"))
                .scopeFilter(scopeFilter)
                .createdAt(Instant.now())
                .build();
        jedis.set("apikey:lookup:" + prefix, keyId);
        jedis.set("apikey:" + keyId, objectMapper.writeValueAsString(apiKey));
    }

    private Map<String, Object> reserve(String workspace) {
        return reservationBodyWithSubject(Map.of("tenant", TENANT_A, "workspace", workspace), 100, "TOKENS");
    }

    private String reservationIdFor(String apiKey, String workspace) {
        ResponseEntity<Map> resp = post("/v1/reservations", apiKey, reserve(workspace));
        assertThat(resp.getStatusCode().value()).as("reserve %s: %s", workspace, resp.getBody()).isEqualTo(200);
        return (String) resp.getBody().get("reservation_id");
    }

    private Map<String, Object> withWorkspace(Map<String, Object> body, String workspace) {
        Map<String, Object> copy = new HashMap<>(body);
        copy.put("subject", Map.of("tenant", TENANT_A, "workspace", workspace));
        return copy;
    }

    private static void assertForbidden(ResponseEntity<Map> resp) {
        assertThat(resp.getStatusCode().value()).as("body: %s", resp.getBody()).isEqualTo(403);
        assertThat(resp.getBody().get("error")).isEqualTo("FORBIDDEN");
    }

    @Test
    void reserveInsideFilterSucceeds() {
        reservationIdFor(DEV_KEY, "dev");
    }

    @Test
    @SuppressWarnings("unchecked")
    void permittedLeafChargesTheParentButTheParentStaysHiddenFromBalances() {
        String tenantPath = "tenant:" + TENANT_A;
        ResponseEntity<Map> resp = post("/v1/reservations", DEV_KEY, reserve("dev"));
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        // The atomic reserve holds the ancestor too, and the receipt reports its balance.
        assertThat(getBudgetFromRedis(tenantPath, "TOKENS").get("reserved")).isEqualTo("100");
        List<Map<String, Object>> receiptBalances = (List<Map<String, Object>>) resp.getBody().get("balances");
        assertThat(receiptBalances).extracting(b -> b.get("scope_path")).contains(tenantPath, DEV);

        // A separate balance query applies the filter to each budget's own path.
        List<Map<String, Object>> listed = (List<Map<String, Object>>) get(
                "/v1/balances?tenant=" + TENANT_A + "&include_children=true", DEV_KEY).getBody().get("balances");
        assertThat(listed).extracting(b -> b.get("scope_path")).containsExactly(DEV);
    }

    @Test
    void reserveOutsideFilterIsForbiddenAndLeavesBudgetUntouched() {
        assertForbidden(post("/v1/reservations", DEV_KEY, reserve("prod")));
        assertThat(getBudgetFromRedis(PROD, "TOKENS").get("reserved")).isEqualTo("0");
    }

    @Test
    void tenantOnlySubjectIsOutsideAWorkspaceFilter() {
        assertForbidden(post("/v1/reservations", DEV_KEY, reservationBody(TENANT_A, 100)));
    }

    @Test
    void dryRunOutsideFilterIsForbidden() {
        Map<String, Object> body = new HashMap<>(reserve("prod"));
        body.put("dry_run", true);
        assertForbidden(post("/v1/reservations", DEV_KEY, body));
    }

    @Test
    void decideAndEventsAreFiltered() {
        assertForbidden(post("/v1/decide", DEV_KEY, withWorkspace(decisionBody(TENANT_A, 10), "prod")));
        assertForbidden(post("/v1/events", DEV_KEY, withWorkspace(eventBody(TENANT_A, 10), "prod")));

        assertThat(post("/v1/decide", DEV_KEY, withWorkspace(decisionBody(TENANT_A, 10), "dev"))
                .getStatusCode().value()).isEqualTo(200);
        assertThat(post("/v1/events", DEV_KEY, withWorkspace(eventBody(TENANT_A, 10), "dev"))
                .getStatusCode().value()).isEqualTo(201);
    }

    @Test
    void reservationOutsideFilterCannotBeReadOrMutated() {
        String prodId = reservationIdFor(API_KEY_SECRET_A, "prod");

        assertForbidden(get("/v1/reservations/" + prodId, DEV_KEY));
        assertForbidden(post("/v1/reservations/" + prodId + "/extend", DEV_KEY, extendBody(1000)));
        assertForbidden(post("/v1/reservations/" + prodId + "/commit", DEV_KEY, commitBody(50)));
        assertForbidden(post("/v1/reservations/" + prodId + "/release", DEV_KEY, releaseBody()));

        assertThat(getReservationStateFromRedis(prodId).get("state")).isEqualTo("ACTIVE");
    }

    @Test
    void reservationInsideFilterCanBeReadAndMutated() {
        String devId = reservationIdFor(DEV_KEY, "dev");

        assertThat(get("/v1/reservations/" + devId, DEV_KEY).getStatusCode().value()).isEqualTo(200);
        assertThat(post("/v1/reservations/" + devId + "/extend", DEV_KEY, extendBody(1000))
                .getStatusCode().value()).isEqualTo(200);
        assertThat(post("/v1/reservations/" + devId + "/commit", DEV_KEY, commitBody(50))
                .getStatusCode().value()).isEqualTo(200);

        String releaseId = reservationIdFor(DEV_KEY, "dev");
        assertThat(post("/v1/reservations/" + releaseId + "/release", DEV_KEY, releaseBody())
                .getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void scopeCheckOnUnknownReservationKeepsNotFound() {
        ResponseEntity<Map> resp = post("/v1/reservations/" + UUID.randomUUID() + "/commit", DEV_KEY, commitBody(5));
        assertThat(resp.getStatusCode().value()).isEqualTo(404);
    }

    @Test
    @SuppressWarnings("unchecked")
    void listReservationsOmitsRecordsOutsideFilter() {
        String devId = reservationIdFor(DEV_KEY, "dev");
        String prodId = reservationIdFor(API_KEY_SECRET_A, "prod");

        ResponseEntity<Map> resp = get("/v1/reservations?tenant=" + TENANT_A + "&limit=200", DEV_KEY);
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        List<Map<String, Object>> rows = (List<Map<String, Object>>) resp.getBody().get("reservations");
        List<Object> ids = rows.stream().map(r -> r.get("reservation_id")).toList();
        assertThat(ids).contains(devId).doesNotContain(prodId);
        assertThat(rows).allSatisfy(r -> assertThat((String) r.get("scope_path")).contains("workspace:dev"));

        // The unrestricted key still sees both.
        List<Map<String, Object>> all = (List<Map<String, Object>>) get(
                "/v1/reservations?tenant=" + TENANT_A + "&limit=200", API_KEY_SECRET_A).getBody().get("reservations");
        assertThat(all.stream().map(r -> r.get("reservation_id")).toList()).contains(devId, prodId);
    }

    @Test
    @SuppressWarnings("unchecked")
    void sortedPaginationNeverExposesHiddenRowsInRowsOrCursors() {
        reservationIdFor(DEV_KEY, "dev");
        reservationIdFor(DEV_KEY, "dev");
        reservationIdFor(API_KEY_SECRET_A, "prod");
        reservationIdFor(API_KEY_SECRET_A, "prod");

        String cursor = null;
        int rows = 0;
        for (int page = 0; page < 10; page++) {
            String url = "/v1/reservations?tenant=" + TENANT_A + "&limit=1&sort_by=scope_path&sort_dir=desc"
                    + (cursor == null ? "" : "&cursor=" + cursor);
            ResponseEntity<Map> resp = get(url, DEV_KEY);
            assertThat(resp.getStatusCode().value()).as("page %s: %s", page, resp.getBody()).isEqualTo(200);
            List<Map<String, Object>> items = (List<Map<String, Object>>) resp.getBody().get("reservations");
            assertThat(items).allSatisfy(r -> assertThat((String) r.get("scope_path")).contains("workspace:dev"));
            rows += items.size();
            cursor = (String) resp.getBody().get("next_cursor");
            if (cursor == null) break;
            String decoded = new String(java.util.Base64.getUrlDecoder().decode(cursor),
                    java.nio.charset.StandardCharsets.UTF_8);
            assertThat(decoded).doesNotContain("workspace:prod");
        }
        assertThat(rows).isEqualTo(2);
    }

    @Test
    @SuppressWarnings("unchecked")
    void balancesOmitScopesOutsideFilter() {
        ResponseEntity<Map> resp = get("/v1/balances?tenant=" + TENANT_A + "&include_children=true", DEV_KEY);
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        List<Map<String, Object>> balances = (List<Map<String, Object>>) resp.getBody().get("balances");
        assertThat(balances).isNotEmpty();
        assertThat(balances).allSatisfy(b -> assertThat((String) b.get("scope_path")).isEqualTo(DEV));
    }

    @Test
    void replayWithoutAStoredHashCannotReturnAnOutOfFilterReceipt() {
        // An unrestricted caller writes prod receipts under known idempotency keys...
        Map<String, Object> prodReserve = new HashMap<>(reserve("prod"));
        String reserveKey = (String) prodReserve.get("idempotency_key");
        assertThat(post("/v1/reservations", API_KEY_SECRET_A, prodReserve).getStatusCode().value()).isEqualTo(200);
        Map<String, Object> prodEvent = withWorkspace(eventBody(TENANT_A, 10), "prod");
        String eventKey = (String) prodEvent.get("idempotency_key");
        assertThat(post("/v1/events", API_KEY_SECRET_A, prodEvent).getStatusCode().value()).isEqualTo(201);

        // ...and the payload-hash companions are gone (evicted, or legacy rows).
        try (Jedis jedis = jedisPool.getResource()) {
            jedis.del("idem:" + TENANT_A + ":reserve:" + reserveKey + ":hash");
            jedis.del("idem:" + TENANT_A + ":event:" + eventKey + ":hash");
        }

        // The dev key replays those keys with an in-filter subject: no prod receipt leaks.
        Map<String, Object> devReserve = new HashMap<>(reserve("dev"));
        devReserve.put("idempotency_key", reserveKey);
        assertForbidden(post("/v1/reservations", DEV_KEY, devReserve));
        Map<String, Object> devEvent = withWorkspace(eventBody(TENANT_A, 10), "dev");
        devEvent.put("idempotency_key", eventKey);
        assertForbidden(post("/v1/events", DEV_KEY, devEvent));
    }

    @Test
    void wildcardKindFilterMatchesAnySegmentOfThatKind() {
        seedAgentBudget();
        Map<String, Object> agentBody = reservationBodyWithSubject(
                Map.of("tenant", TENANT_A, "workspace", "prod", "agent", "bot-1"), 10, "TOKENS");
        assertThat(post("/v1/reservations", AGENT_KEY, agentBody).getStatusCode().value()).isEqualTo(200);
        assertForbidden(post("/v1/reservations", AGENT_KEY, reserve("prod")));
    }

    private void seedAgentBudget() {
        try (Jedis jedis = jedisPool.getResource()) {
            seedScopeBudget(jedis, PROD + "/agent:bot-1", "TOKENS", 100_000, 0);
        }
    }
}
