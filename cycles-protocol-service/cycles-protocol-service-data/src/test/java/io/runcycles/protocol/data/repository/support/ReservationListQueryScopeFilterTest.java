package io.runcycles.protocol.data.repository.support;

import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** API key scope_filter folded into the list query (cycles-protocol-v0 0.1.25.17). */
class ReservationListQueryScopeFilterTest {

    private static ReservationListQuery query(List<String> keyFilter) {
        return ReservationListQuery.builder("acme", 50)
            .keyScopeFilter(keyFilter)
            .scopes("dev", null, null, null, null)
            .build();
    }

    @Test
    void keyFilterSurvivesALaterScopesCallAndForcesPostIndexFiltering() {
        ReservationListQuery q = query(List.of("workspace:dev"));
        assertThat(q.scopes().keyScopeFilter()).containsExactly("workspace:dev");
        assertThat(q.scopes().workspace()).isEqualTo("dev");
        assertThat(q.hasPostIndexFilters()).isTrue();
        assertThat(ReservationListQuery.builder("acme", 50).keyScopeFilter(List.of("agent:*")).build()
            .hasPostIndexFilters()).isTrue();
    }

    @Test
    void matchesAppliesBothRequestAndKeyFilters() {
        ReservationListQuery.ScopeFilters scopes =
            new ReservationListQuery.ScopeFilters(null, null, null, null, null, List.of("workspace:dev"));
        assertThat(scopes.matches("tenant:acme/workspace:dev")).isTrue();
        assertThat(scopes.matches("tenant:acme/workspace:prod")).isFalse();
        assertThat(scopes.matches(null)).isFalse();
        assertThat(ReservationListQuery.ScopeFilters.NONE.keyScopeFilter()).isEmpty();
        assertThat(ReservationListQuery.ScopeFilters.NONE.matches("tenant:acme/workspace:prod")).isTrue();
    }

    @Test
    void unrestrictedQueriesKeepTheirEstablishedCursorHash() {
        String plain = ReservationListQuery.builder("acme", 50).scopes("dev", null, null, null, null).build()
            .filterHash();
        assertThat(query(null).filterHash()).isEqualTo(plain);
        assertThat(query(List.of()).filterHash()).isEqualTo(plain);
        assertThat(query(List.of("workspace:dev")).filterHash()).isNotEqualTo(plain);
        assertThat(query(List.of("workspace:dev")).filterHash())
            .isNotEqualTo(query(List.of("workspace:other")).filterHash());
        assertThat(query(Collections.singletonList(null)).filterHash()).isNotEqualTo(plain);
    }

    @Test
    void cursorBindingIsUnambiguousAndOrderIndependent() {
        // A comma inside one entry must not collide with two entries.
        assertThat(query(List.of("workspace:a,agent:b")).filterHash())
            .isNotEqualTo(query(List.of("workspace:a", "agent:b")).filterHash());
        assertThat(query(List.of("agent:*", "workspace:dev")).filterHash())
            .isEqualTo(query(List.of("workspace:dev", "agent:*")).filterHash());
        assertThat(ReservationListQuery.canonicalFilterBinding(java.util.Arrays.asList(null, "ab")))
            .isEqualTo("-;2:ab");
    }

    @Test
    void equalityAndTextIncludeTheKeyFilter() {
        ReservationListQuery.ScopeFilters a =
            new ReservationListQuery.ScopeFilters("dev", null, null, null, null, List.of("workspace:dev"));
        ReservationListQuery.ScopeFilters b =
            new ReservationListQuery.ScopeFilters("dev", null, null, null, null, List.of("workspace:dev"));
        ReservationListQuery.ScopeFilters c = new ReservationListQuery.ScopeFilters("dev", null, null, null, null);
        assertThat(a).isEqualTo(b).hasSameHashCodeAs(b).isNotEqualTo(c);
        assertThat(a.toString()).contains("keyScopeFilter=[workspace:dev]");
        assertThat(a.withKeyScopeFilter(null)).isEqualTo(c);
    }
}
