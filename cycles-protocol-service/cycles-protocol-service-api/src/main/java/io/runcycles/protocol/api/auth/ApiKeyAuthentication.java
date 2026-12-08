package io.runcycles.protocol.api.auth;

import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.List;

public class ApiKeyAuthentication extends AbstractAuthenticationToken {
    private final String apiKey;
    private final String tenantId;
    private final String keyId;
    private final List<String> permissions;
    private final List<String> scopeFilter;

    public ApiKeyAuthentication(
            String apiKey,
            String tenantId,
            String keyId,
            List<String> permissions) {
        this(apiKey, tenantId, keyId, permissions, null);
    }

    public ApiKeyAuthentication(
            String apiKey,
            String tenantId,
            String keyId,
            List<String> permissions,
            List<String> scopeFilter) {

        super(permissions.stream()
                .map(SimpleGrantedAuthority::new)
                .toList());

        this.apiKey = apiKey;
        this.tenantId = tenantId;
        this.keyId = keyId;
        this.permissions = permissions;
        // Null entries are kept: they match nothing, so a filter of only null or blank
        // entries denies every scope, exactly as on the admin plane.
        this.scopeFilter = scopeFilter == null ? List.of()
                : java.util.Collections.unmodifiableList(new java.util.ArrayList<>(scopeFilter));
        setAuthenticated(true);
    }

    public String getTenantId() {
        return tenantId;
    }

    public String getKeyId() {
        return keyId;
    }

    /** The key's scope_filter as stored; empty when the key has no scope restriction. */
    public List<String> getScopeFilter() {
        return scopeFilter;
    }

    @Override
    public Object getCredentials() {
        return apiKey;
    }

    @Override
    public Object getPrincipal() {
        return tenantId;
    }
}
