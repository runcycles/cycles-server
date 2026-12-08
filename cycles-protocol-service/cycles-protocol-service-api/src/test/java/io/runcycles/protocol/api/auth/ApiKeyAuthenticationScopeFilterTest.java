package io.runcycles.protocol.api.auth;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ApiKeyAuthenticationScopeFilterTest {

    @Test
    void absentFilterIsEmpty() {
        assertThat(new ApiKeyAuthentication("k", "acme", "id", List.of()).getScopeFilter()).isEmpty();
        assertThat(new ApiKeyAuthentication("k", "acme", "id", List.of(), null).getScopeFilter()).isEmpty();
        assertThat(new ApiKeyAuthentication("k", "acme", "id", List.of(), Collections.emptyList())
                .getScopeFilter()).isEmpty();
    }

    @Test
    void nullEntriesAreKeptSoTheyDenyRatherThanUnrestrict() {
        assertThat(new ApiKeyAuthentication("k", "acme", "id", List.of(), Collections.singletonList(null))
                .getScopeFilter()).hasSize(1).containsNull();
        assertThat(new ApiKeyAuthentication("k", "acme", "id", List.of(), Arrays.asList("workspace:eng", null))
                .getScopeFilter()).containsExactly("workspace:eng", null);
    }

    @Test
    void filterIsImmutable() {
        List<String> filter = new ApiKeyAuthentication("k", "acme", "id", List.of(), List.of("workspace:eng"))
                .getScopeFilter();
        assertThatThrownBy(() -> filter.add("x")).isInstanceOf(UnsupportedOperationException.class);
    }
}
