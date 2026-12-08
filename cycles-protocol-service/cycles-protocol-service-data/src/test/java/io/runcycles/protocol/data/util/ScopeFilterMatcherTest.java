package io.runcycles.protocol.data.util;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ScopeFilterMatcherTest {

    private static final String PATH = "tenant:acme/workspace:eng/agent:bot-1";

    @Test
    void nullOrEmptyFilterIsUnrestricted() {
        assertThat(ScopeFilterMatcher.isUnrestricted(null)).isTrue();
        assertThat(ScopeFilterMatcher.isUnrestricted(List.of())).isTrue();
        assertThat(ScopeFilterMatcher.permits(null, PATH)).isTrue();
        assertThat(ScopeFilterMatcher.permits(List.of(), null)).isTrue();
        assertThat(ScopeFilterMatcher.isUnrestricted(List.of("workspace:eng"))).isFalse();
    }

    @Test
    void exactEntryMatchesAnEqualSegment() {
        assertThat(ScopeFilterMatcher.permits(List.of("workspace:eng"), PATH)).isTrue();
        assertThat(ScopeFilterMatcher.permits(List.of("tenant:acme"), PATH)).isTrue();
        assertThat(ScopeFilterMatcher.permits(List.of("workspace:sales"), PATH)).isFalse();
        // Substrings and partial segments never match.
        assertThat(ScopeFilterMatcher.permits(List.of("workspace:en"), PATH)).isFalse();
        assertThat(ScopeFilterMatcher.permits(List.of("tenant:acme/workspace:eng"), PATH)).isFalse();
    }

    @Test
    void kindWildcardMatchesAnySegmentOfThatKind() {
        assertThat(ScopeFilterMatcher.permits(List.of("agent:*"), PATH)).isTrue();
        assertThat(ScopeFilterMatcher.permits(List.of("toolset:*"), PATH)).isFalse();
        assertThat(ScopeFilterMatcher.permits(List.of("agent:*"), "tenant:acme/workspace:eng")).isFalse();
    }

    @Test
    void bareStarAndBlankEntriesMatchNothing() {
        assertThat(ScopeFilterMatcher.permits(List.of("*"), PATH)).isFalse();
        assertThat(ScopeFilterMatcher.permits(List.of(":*"), PATH)).isFalse();
        assertThat(ScopeFilterMatcher.permits(Arrays.asList(null, " ", ""), PATH)).isFalse();
    }

    @Test
    void anyMatchingEntryIsEnough() {
        assertThat(ScopeFilterMatcher.permits(List.of("workspace:sales", "agent:bot-1"), PATH)).isTrue();
    }

    @Test
    void restrictedFilterRejectsMissingPath() {
        assertThat(ScopeFilterMatcher.permits(List.of("workspace:eng"), null)).isFalse();
        assertThat(ScopeFilterMatcher.permits(List.of("workspace:eng"), " ")).isFalse();
    }

    @Test
    void filterOfOnlyNullOrBlankEntriesDeniesEverything() {
        assertThat(ScopeFilterMatcher.isUnrestricted(Collections.singletonList(null))).isFalse();
        assertThat(ScopeFilterMatcher.permits(Collections.singletonList(null), PATH)).isFalse();
    }

    @Test
    void entriesAreComparedExactlySoUppercaseEntriesMatchNothing() {
        // Parity with the admin plane: canonical paths are lowercase and entries are not folded.
        assertThat(ScopeFilterMatcher.permits(List.of("Workspace:ENG"), PATH)).isFalse();
        assertThat(ScopeFilterMatcher.permits(List.of("AGENT:*"), PATH)).isFalse();
    }
}
