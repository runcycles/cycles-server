package io.runcycles.protocol.data.util;

import java.util.List;

/**
 * API key {@code scope_filter} matching for the runtime plane (cycles-protocol-v0
 * 0.1.25.17, AUTH &amp; TENANCY "API key scope restriction").
 *
 * <p>Uses the governance segment rule, so one filter means the same thing on both planes:
 * <ul>
 *   <li>an entry {@code kind:value} matches when one {@code /}-separated segment of the
 *       canonical scope path equals it;</li>
 *   <li>an entry {@code kind:*} matches when one segment starts with {@code kind:};</li>
 *   <li>a bare {@code *}, null and blank entries match nothing, so a filter holding only
 *       such entries denies every scope;</li>
 *   <li>a null or empty filter applies no restriction.</li>
 * </ul>
 * Entries are compared exactly, as on the admin plane. Canonical scope paths are lowercase,
 * so an entry containing uppercase letters matches nothing.
 */
public final class ScopeFilterMatcher {

    private ScopeFilterMatcher() {}

    /** True when the filter restricts nothing (null or empty). */
    public static boolean isUnrestricted(List<String> scopeFilter) {
        return scopeFilter == null || scopeFilter.isEmpty();
    }

    /**
     * True when {@code scopePath} is permitted by {@code scopeFilter}. A restricted filter
     * never permits a null or blank path.
     */
    public static boolean permits(List<String> scopeFilter, String scopePath) {
        if (isUnrestricted(scopeFilter)) {
            return true;
        }
        if (scopePath == null || scopePath.isBlank()) {
            return false;
        }
        String[] segments = scopePath.split("/");
        for (String entry : scopeFilter) {
            if (entry != null && !entry.isBlank()
                    && matchesEntry(segments, entry)) {
                return true;
            }
        }
        return false;
    }

    static boolean matchesEntry(String[] segments, String entry) {
        if (entry.endsWith(":*") && entry.length() > 2) {
            String prefix = entry.substring(0, entry.length() - 1);
            for (String segment : segments) {
                if (segment.startsWith(prefix)) {
                    return true;
                }
            }
            return false;
        }
        for (String segment : segments) {
            if (segment.equals(entry)) {
                return true;
            }
        }
        return false;
    }
}
