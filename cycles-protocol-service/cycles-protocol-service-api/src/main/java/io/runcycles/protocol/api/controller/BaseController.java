package io.runcycles.protocol.api.controller;

import io.runcycles.protocol.api.auth.AdminApiKeyAuthentication;
import io.runcycles.protocol.api.auth.ApiKeyAuthentication;
import io.runcycles.protocol.data.util.ScopeFilterMatcher;
import io.runcycles.protocol.api.filter.RequestIdFilter;
import io.runcycles.protocol.api.filter.TraceContextFilter;
import io.runcycles.protocol.data.exception.CyclesProtocolException;
import io.runcycles.protocol.data.service.ScopeDerivationService;
import io.runcycles.protocol.data.util.TraceContext;
import io.runcycles.protocol.model.Enums;
import io.runcycles.protocol.model.Subject;
import io.runcycles.protocol.model.event.Actor;
import io.runcycles.protocol.model.event.ActorType;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

abstract public class BaseController {
    private static final Logger LOG = LoggerFactory.getLogger(BaseController.class);

    public static final String PERM_RESERVATIONS_CREATE = "reservations:create";
    public static final String PERM_RESERVATIONS_COMMIT = "reservations:commit";
    public static final String PERM_RESERVATIONS_RELEASE = "reservations:release";
    public static final String PERM_RESERVATIONS_EXTEND = "reservations:extend";
    public static final String PERM_RESERVATIONS_LIST = "reservations:list";
    public static final String PERM_BALANCES_READ = "balances:read";

    /**
     * Kill switch for API-key permission enforcement. Enforced by default; an operator
     * whose fleet still carries keys minted without a permission list can set this to
     * false while those keys are re-issued.
     */
    @Value("${cycles.auth.enforce-permissions:true}")
    private boolean enforcePermissions = true;

    /** Stateless; used to build the canonical subject scope path without bean wiring. */
    private static final ScopeDerivationService SCOPE_PATHS = new ScopeDerivationService();

    /**
     * The scope_filter of the authenticated tenant key, or an empty list when the
     * request is unrestricted (no filter, or admin-on-behalf-of). The rule is normative
     * (cycles-protocol-v0 0.1.25.17), so there is deliberately no switch to disable it;
     * a key with a wrong filter is corrected through the governance API.
     */
    protected List<String> activeScopeFilter() {
        if (isAdminAuth()) return List.of();
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth instanceof ApiKeyAuthentication apiAuth) {
            return apiAuth.getScopeFilter();
        }
        return List.of();
    }

    /** True when the authenticated key restricts which scopes it may touch. */
    protected boolean hasScopeFilter() {
        return !ScopeFilterMatcher.isUnrestricted(activeScopeFilter());
    }

    /**
     * Spec 0.1.25.17: reserve (incl. dry_run), decide and events require the canonical
     * scope path of the request subject to match the key's scope_filter.
     */
    protected void enforceSubjectScopeFilter(Subject subject) {
        List<String> filter = activeScopeFilter();
        if (ScopeFilterMatcher.isUnrestricted(filter)) return;
        enforceScopePath(filter, SCOPE_PATHS.buildScopePath(subject));
    }

    /**
     * Spec 0.1.25.17: get/commit/release/extend require the reservation's scope_path to
     * match the key's scope_filter.
     */
    protected void enforceScopeFilter(String scopePath) {
        List<String> filter = activeScopeFilter();
        if (ScopeFilterMatcher.isUnrestricted(filter)) return;
        enforceScopePath(filter, scopePath);
    }

    /**
     * Spec 0.1.25.17: scope authorization precedes idempotent replay. The subject was
     * checked before the write, but a replay returns the ORIGINAL receipt, which can
     * belong to another scope when the stored payload hash is unavailable. A scoped key
     * therefore re-checks the replayed receipt's leaf scope; an unknown scope fails closed.
     */
    protected void enforceReplayScopeFilter(boolean replay, String leafScopePath, List<String> affectedScopes) {
        if (!replay) return;
        List<String> filter = activeScopeFilter();
        if (ScopeFilterMatcher.isUnrestricted(filter)) return;
        String leaf = leafScopePath;
        if (leaf == null && affectedScopes != null && !affectedScopes.isEmpty()) {
            leaf = affectedScopes.get(affectedScopes.size() - 1);
        }
        enforceScopePath(filter, leaf);
    }

    private void enforceScopePath(List<String> filter, String scopePath) {
        if (!ScopeFilterMatcher.permits(filter, scopePath)) {
            // Generic message: echoing a stored scope_path would disclose the very
            // scope the key is not allowed to see.
            throw new CyclesProtocolException(Enums.ErrorCode.FORBIDDEN,
                    "Requested scope is outside the API key's scope_filter", 403);
        }
    }

    /**
     * Enforce the governance spec's tenant runtime permissions (Permission schema:
     * reservations:create/commit/release/extend/list, balances:read). The key must
     * carry EVERY listed permission. Wildcards follow the spec's normative rule:
     * admin:read satisfies any {@code *:read} requirement; nothing satisfies the
     * reservation permissions except the permission itself. Admin-on-behalf-of
     * requests are authorised by the admin key and bypass this check.
     */
    protected void requirePermission(String... required) {
        if (!enforcePermissions || isAdminAuth()) return;
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        java.util.Set<String> granted = new java.util.HashSet<>();
        if (auth != null) {
            for (GrantedAuthority authority : auth.getAuthorities()) {
                granted.add(authority.getAuthority());
            }
        }
        for (String permission : required) {
            boolean satisfied = granted.contains(permission)
                    || (permission.endsWith(":read") && granted.contains("admin:read"));
            if (!satisfied) {
                throw CyclesProtocolException.insufficientPermissions(permission);
            }
        }
    }

    public String extractAuthTenantId(){
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth instanceof ApiKeyAuthentication apiAuth) {
            return apiAuth.getTenantId();
        }
        // Admin auth has no effective tenant — admin callers must
        // specify it explicitly (e.g. via the ?tenant query param on
        // listReservations) or implicitly via a path-templated id.
        return null;
    }

    /**
     * v0.1.25.8 (cycles-protocol revision 2026-04-13): admin-on-behalf-of
     * marker. True when this request was authenticated via X-Admin-API-Key
     * on a dual-auth-allowlisted endpoint. Controllers branch on this to:
     *   - skip tenant ownership checks (admin can act across tenants)
     *   - require explicit tenant in query params (no effective tenant)
     *   - tag emitted events with ActorType.ADMIN_ON_BEHALF_OF
     */
    protected boolean isAdminAuth() {
        return SecurityContextHolder.getContext().getAuthentication()
            instanceof AdminApiKeyAuthentication;
    }

    /**
     * Build Actor from current auth context and request. For tenant-key
     * callers: ActorType.API_KEY with the resolved key_id. For admin
     * callers: ActorType.ADMIN_ON_BEHALF_OF with no key_id (admin keys
     * aren't persisted as ApiKey records — they're a server-config
     * value compared in the filter).
     */
    protected Actor buildActor(HttpServletRequest request) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        String sourceIp = request != null ? request.getRemoteAddr() : null;
        if (auth instanceof AdminApiKeyAuthentication) {
            return Actor.builder()
                    .type(ActorType.ADMIN_ON_BEHALF_OF)
                    .sourceIp(sourceIp)
                    .build();
        }
        String keyId = auth instanceof ApiKeyAuthentication apiAuth ? apiAuth.getKeyId() : null;
        return Actor.builder()
                .type(ActorType.API_KEY)
                .keyId(keyId)
                .sourceIp(sourceIp)
                .build();
    }
    public void authorizeTenant (String tenantFromRequest){
        // Admin callers bypass tenant ownership checks — they're allowed
        // to act across tenants on the small allowlisted set of
        // reservation endpoints. The filter has already validated the
        // admin key; controllers handle the explicit tenant scoping
        // (e.g. listReservations requires ?tenant when admin).
        if (isAdminAuth()) return;
        if (LOG.isDebugEnabled()) {
            LOG.debug("Authorizing tenant: tenantFromRequest={}", safeLogValue(tenantFromRequest));
        }
        String tenantFromAuthorization = extractAuthTenantId ();
        if (tenantFromRequest != null && !tenantFromRequest.isBlank()){
            if (!tenantFromRequest.equals(tenantFromAuthorization)){
                throw new CyclesProtocolException(Enums.ErrorCode.FORBIDDEN, "Tenant provided in the request body does not match tenant resolved from authorization token",403) ;
            }
        }
        if (LOG.isDebugEnabled()) {
            LOG.debug("Authorization status: request is not tenant based, or tenant provided in request matches the one resolved from API key: tenantFromRequest={},tenantFromAuthorization={}",
                    safeLogValue(tenantFromRequest), safeLogValue(tenantFromAuthorization));
        }
    }

    /** Return the X-Request-Id attribute set by RequestIdFilter, or null. */
    protected String resolveRequestId(HttpServletRequest request) {
        if (request == null) return null;
        Object v = request.getAttribute(RequestIdFilter.REQUEST_ID_ATTRIBUTE);
        return v != null ? v.toString() : null;
    }

    /** Return the trace_id attribute set by TraceContextFilter, or null. */
    protected String resolveTraceId(HttpServletRequest request) {
        return TraceContextFilter.currentTraceId(request);
    }

    /** Return the full TraceContext (trace_id + trace_flags + inbound-W3C flag) captured by the filter. */
    protected TraceContext resolveTraceContext(HttpServletRequest request) {
        return TraceContextFilter.currentContext(request);
    }

    protected String safeLogValue(Object value) {
        if (value == null) {
            return null;
        }
        return value.toString().replace('\r', ' ').replace('\n', ' ');
    }

    protected void logRequest(Logger logger, HttpServletRequest request, String operation,
                              String tenant, String reservationId) {
        // Per-request logging is DEBUG, not INFO: emitting (and lock-contending on)
        // a synchronous log line per call on the reserve/commit/release/event hot
        // path regressed p50 ~40% and 32-thread throughput ~28%. The isDebugEnabled
        // guard keeps the args (sanitize/attribute lookups) out of the hot path when
        // DEBUG is off. Exception and side-effect-failure logs stay at INFO/WARN.
        if (!logger.isDebugEnabled()) {
            return;
        }
        logger.debug("{} tenant={} reservation_id={} request_id={} trace_id={} admin={}",
                operation, safeLogValue(tenant), safeLogValue(reservationId), resolveRequestId(request),
                resolveTraceId(request), isAdminAuth());
    }

    protected void logRequest(Logger logger, HttpServletRequest request, String operation,
                              String tenant) {
        logRequest(logger, request, operation, tenant, null);
    }

    protected void logSideEffectFailure(Logger logger, HttpServletRequest request, String operation,
                                        String tenant, String reservationId, Exception e) {
        logger.warn("Non-blocking side effect failed: operation={} tenant={} reservation_id={} request_id={} trace_id={} error={}",
                operation, safeLogValue(tenant), safeLogValue(reservationId),
                resolveRequestId(request), resolveTraceId(request),
                safeLogValue(e.toString()), e);
    }

    public void validateIdempotencyHeader(String headerKey, String bodyKey) {
        if (headerKey != null && bodyKey != null && !headerKey.equals(bodyKey)) {
            throw new CyclesProtocolException(Enums.ErrorCode.INVALID_REQUEST,
                "X-Idempotency-Key header does not match idempotency_key in request body", 400);
        }
    }

    /**
     * YAML spec: Subject uses anyOf — at least one standard field must be provided.
     * A Subject with only dimensions is invalid.
     */
    public void validateSubject(Subject subject) {
        if (subject == null || !subject.hasAtLeastOneStandardField()) {
            throw new CyclesProtocolException(Enums.ErrorCode.INVALID_REQUEST,
                "Subject must have at least one standard field (tenant, workspace, app, workflow, agent, or toolset)", 400);
        }
    }
}
