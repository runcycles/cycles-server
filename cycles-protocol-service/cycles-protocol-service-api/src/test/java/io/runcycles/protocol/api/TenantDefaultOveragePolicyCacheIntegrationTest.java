package io.runcycles.protocol.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import redis.clients.jedis.Jedis;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * With the production tenant-config cache enabled, an edited default_commit_overage_policy applies
 * to the next request: reserve.lua and event.lua read it from the tenant record, not the cache.
 */
@DisplayName("Tenant default overage policy is read live, not from the tenant-config cache")
@TestPropertySource(properties = "cycles.tenant-config.cache-ttl-ms=60000")
class TenantDefaultOveragePolicyCacheIntegrationTest extends BaseIntegrationTest {

    private ResponseEntity<Map> postInheriting(String path, Map<String, Object> body) {
        body.remove("overage_policy");
        return post(path, API_KEY_SECRET_A, body);
    }

    @Test
    void anEditedTenantDefaultAppliesToTheNextRequest() throws Exception {
        try (Jedis jedis = jedisPool.getResource()) {
            seedTenant(jedis, TENANT_A, "ALLOW_IF_AVAILABLE", null, null, null);
        }
        ResponseEntity<Map> warm = postInheriting("/v1/reservations",
                reservationBodyWithSubject(Map.of("tenant", TENANT_A), 100, "TOKENS"));
        assertThat(warm.getStatusCode().value()).isEqualTo(200);
        assertThat(getReservationStateFromRedis((String) warm.getBody().get("reservation_id")).get("overage_policy"))
                .isEqualTo("ALLOW_IF_AVAILABLE");

        try (Jedis jedis = jedisPool.getResource()) {
            seedTenant(jedis, TENANT_A, "REJECT", null, null, null);
        }
        ResponseEntity<Map> next = postInheriting("/v1/reservations",
                reservationBodyWithSubject(Map.of("tenant", TENANT_A), 100, "TOKENS"));
        assertThat(next.getStatusCode().value()).isEqualTo(200);
        assertThat(getReservationStateFromRedis((String) next.getBody().get("reservation_id")).get("overage_policy"))
                .isEqualTo("REJECT");

        try (Jedis jedis = jedisPool.getResource()) {
            jedis.hset("budget:tenant:" + TENANT_A + ":TOKENS", "remaining", "50");
        }
        ResponseEntity<Map> event = post("/v1/events", API_KEY_SECRET_A, eventBody(TENANT_A, 100));
        assertThat(event.getStatusCode().value()).as("body: %s", event.getBody()).isEqualTo(409);
        assertThat(event.getBody().get("error")).isEqualTo("BUDGET_EXCEEDED");
    }
}
