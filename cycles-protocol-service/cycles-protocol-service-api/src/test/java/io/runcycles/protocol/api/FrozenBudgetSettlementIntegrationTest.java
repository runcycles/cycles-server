package io.runcycles.protocol.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import redis.clients.jedis.Jedis;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * cycles-protocol-v0 0.1.25.18, ERROR SEMANTICS "Budget status": FROZEN blocks new spend (live reserve,
 * events) and evaluates as DENY (dry_run, decide), but never blocks settling an existing reservation.
 */
@DisplayName("FROZEN budget: new spend blocked, existing reservations settle")
class FrozenBudgetSettlementIntegrationTest extends BaseIntegrationTest {

    private static final String BUDGET_KEY = "budget:tenant:" + TENANT_A + ":TOKENS";

    private String reserve() {
        ResponseEntity<Map> resp = post("/v1/reservations", API_KEY_SECRET_A, reservationBody(TENANT_A, 100));
        assertThat(resp.getStatusCode().value()).as("reserve: %s", resp.getBody()).isEqualTo(200);
        return (String) resp.getBody().get("reservation_id");
    }

    private void freeze() {
        try (Jedis jedis = jedisPool.getResource()) {
            jedis.hset(BUDGET_KEY, "status", "FROZEN");
        }
    }

    private static void assertConflict(ResponseEntity<Map> resp, String error) {
        assertThat(resp.getStatusCode().value()).as("body: %s", resp.getBody()).isEqualTo(409);
        assertThat(resp.getBody().get("error")).isEqualTo(error);
    }

    @Test
    void existingReservationsCommitReleaseAndExtendAfterFreeze() {
        String toCommit = reserve();
        String toRelease = reserve();
        String toExtend = reserve();
        long expiresBefore = Long.parseLong(getReservationStateFromRedis(toExtend).get("expires_at"));
        freeze();

        assertThat(post("/v1/reservations/" + toExtend + "/extend", API_KEY_SECRET_A, extendBody(1000))
                .getStatusCode().value()).isEqualTo(200);
        assertThat(Long.parseLong(getReservationStateFromRedis(toExtend).get("expires_at")))
                .isEqualTo(expiresBefore + 1000);
        assertThat(post("/v1/reservations/" + toCommit + "/commit", API_KEY_SECRET_A, commitBody(60))
                .getStatusCode().value()).isEqualTo(200);
        assertThat(post("/v1/reservations/" + toRelease + "/release", API_KEY_SECRET_A, releaseBody())
                .getStatusCode().value()).isEqualTo(200);

        Map<String, String> budget = getBudgetFromRedis("tenant:" + TENANT_A, "TOKENS");
        assertThat(budget.get("status")).isEqualTo("FROZEN");
        assertThat(budget.get("spent")).isEqualTo("60");
        assertThat(budget.get("reserved")).isEqualTo("100"); // only the extended hold remains
    }

    @Test
    void anExhaustedAncestorIsReportedBeforeAFrozenDescendant() {
        String devPath = "tenant:" + TENANT_A + "/workspace:dev";
        try (Jedis jedis = jedisPool.getResource()) {
            seedScopeBudget(jedis, devPath, "TOKENS", 100_000, 0);
            jedis.hset("budget:" + devPath + ":TOKENS", "status", "FROZEN");
            jedis.hset(BUDGET_KEY, "remaining", "0");
        }
        Map<String, Object> body = reservationBodyWithSubject(
                Map.of("tenant", TENANT_A, "workspace", "dev"), 100, "TOKENS");
        assertConflict(post("/v1/reservations", API_KEY_SECRET_A, body), "BUDGET_EXCEEDED");

        try (Jedis jedis = jedisPool.getResource()) {
            jedis.hset(BUDGET_KEY, "remaining", "1000000");
        }
        assertConflict(post("/v1/reservations", API_KEY_SECRET_A,
                reservationBodyWithSubject(Map.of("tenant", TENANT_A, "workspace", "dev"), 100, "TOKENS")),
                "BUDGET_FROZEN");
    }

    @Test
    void newSpendIsRejectedWhileFrozen() {
        freeze();
        assertConflict(post("/v1/reservations", API_KEY_SECRET_A, reservationBody(TENANT_A, 100)), "BUDGET_FROZEN");
        assertConflict(post("/v1/events", API_KEY_SECRET_A, eventBody(TENANT_A, 10)), "BUDGET_FROZEN");
    }

    @Test
    void evaluationsDenyWithBudgetFrozen() {
        freeze();
        ResponseEntity<Map> decide = post("/v1/decide", API_KEY_SECRET_A, decisionBody(TENANT_A, 10));
        assertThat(decide.getStatusCode().value()).isEqualTo(200);
        assertThat(decide.getBody().get("decision")).isEqualTo("DENY");
        assertThat(decide.getBody().get("reason_code")).isEqualTo("BUDGET_FROZEN");

        Map<String, Object> dryRun = new HashMap<>(reservationBody(TENANT_A, 100));
        dryRun.put("dry_run", true);
        ResponseEntity<Map> dry = post("/v1/reservations", API_KEY_SECRET_A, dryRun);
        assertThat(dry.getStatusCode().value()).isEqualTo(200);
        assertThat(dry.getBody().get("decision")).isEqualTo("DENY");
        assertThat(dry.getBody().get("reason_code")).isEqualTo("BUDGET_FROZEN");
    }
}
