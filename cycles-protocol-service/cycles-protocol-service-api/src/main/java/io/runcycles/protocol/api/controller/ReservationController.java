package io.runcycles.protocol.api.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.runcycles.protocol.data.exception.CyclesProtocolException;
import io.runcycles.protocol.data.repository.RedisReservationRepository;
import io.runcycles.protocol.data.service.EventEmitterService;
import io.runcycles.protocol.data.service.ScopeDerivationService;
import io.runcycles.protocol.model.*;
import io.runcycles.protocol.model.audit.AuditLogEntry;
import io.runcycles.protocol.model.event.*;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import io.swagger.v3.oas.annotations.*;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import org.slf4j.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

/** Cycles Protocol v0.1.25 - Reservation Controller */
@RestController
@RequestMapping("/v1/reservations")
@Tag(name = "Reservations")
@Validated
public class ReservationController extends BaseController{
    private static final Logger LOG = LoggerFactory.getLogger(ReservationController.class);

    @Autowired
    private RedisReservationRepository repository;

    @Autowired
    private EventEmitterService eventEmitter;

    @Autowired
    private ObjectMapper objectMapper;

    /** Stateless; used only to name the scope on a live-denial event. */
    private final ScopeDerivationService scopeDerivation = new ScopeDerivationService();

    /**
     * Live (non-dry) reserve denials. The spec expresses these as 409 errors rather
     * than decision=DENY, but they are the enforcement outcome operators subscribe to
     * {@code reservation.denied} for, so they are emitted the same way as dry_run and
     * /decide denials.
     */
    private static final Set<Enums.ErrorCode> LIVE_DENIAL_CODES = EnumSet.of(
            Enums.ErrorCode.BUDGET_EXCEEDED,
            Enums.ErrorCode.BUDGET_FROZEN,
            Enums.ErrorCode.BUDGET_CLOSED,
            Enums.ErrorCode.OVERDRAFT_LIMIT_EXCEEDED,
            Enums.ErrorCode.DEBT_OUTSTANDING,
            Enums.ErrorCode.TENANT_CLOSED);

    @PostMapping
    @Operation(operationId = "createReservation", summary = "Create budget reservation")
    public ResponseEntity<ReservationCreateResponse> create(
            @RequestHeader(value = "X-Idempotency-Key", required = false) String idempotencyHeader,
            @Valid @RequestBody ReservationCreateRequest request,
            HttpServletRequest httpRequest) {
        logRequest(LOG, httpRequest, "POST /v1/reservations",
                request.getSubject() != null ? request.getSubject().getTenant() : null);
        // Stash the parsed request so a budget-denial `error` envelope can carry it (audit trail).
        httpRequest.setAttribute(
                io.runcycles.protocol.api.exception.GlobalExceptionHandler.EVIDENCE_REQUEST_ATTRIBUTE, request);
        requirePermission(PERM_RESERVATIONS_CREATE);
        validateSubject(request.getSubject());
        validateIdempotencyHeader(idempotencyHeader, request.getIdempotencyKey());
        // Spec: validate subject.tenant against auth, but effective tenant always comes from auth context
        authorizeTenant(request.getSubject().getTenant());
        enforceSubjectScopeFilter(request.getSubject());
        String tenant = extractAuthTenantId();
        // CyclesEvidence: emitting + stamping cycles_evidence + idempotent caching all happen
        // inside createReservation (the idempotent unit), covering reserve AND dry_run; the
        // trace id is threaded through for the envelope's trace_id.
        ReservationCreateResponse response;
        try {
            response = repository.createReservation(request, tenant, resolveTraceId(httpRequest));
        } catch (CyclesProtocolException denial) {
            emitLiveDenialEvent(denial, request, tenant, httpRequest);
            throw denial;
        }
        enforceReplayScopeFilter(response.isIdempotentReplay(), response.getScopePath(),
                response.getAffectedScopes());
        try {
            // Idempotent replay: the original create already emitted its events (the
            // RESERVATION_DENIED deny event and any budget-state transition events);
            // re-emitting on a replay would double-count. Mirrors decide / commit /
            // release, which already skip side-effect events on replay.
            if (!response.isIdempotentReplay()) {
                Actor actor = buildActor(httpRequest);
                if (response.getDecision() == Enums.DecisionEnum.DENY) {
                    // Derive remaining from balances if available
                    Long remaining = null;
                    if (response.getBalances() != null && !response.getBalances().isEmpty()) {
                        remaining = response.getBalances().stream()
                                .filter(b -> b.getRemaining() != null && b.getRemaining().getAmount() != null)
                                .mapToLong(b -> b.getRemaining().getAmount())
                                .min().orElse(0L);
                    }
                    Map<String, Object> actionMap = objectMapper.convertValue(request.getAction(),
                            new com.fasterxml.jackson.core.type.TypeReference<>() {});
                    Map<String, Object> subjectMap = objectMapper.convertValue(request.getSubject(),
                            new com.fasterxml.jackson.core.type.TypeReference<>() {});
                    eventEmitter.emit(EventType.RESERVATION_DENIED, tenant, response.getScopePath(),
                            actor,
                            EventDataReservationDenied.builder()
                                    .scope(response.getScopePath())
                                    .unit(request.getEstimate() != null
                                            ? request.getEstimate().getUnit().name() : null)
                                    .reasonCode(response.getReasonCode() != null
                                            ? response.getReasonCode().name() : null)
                                    .requestedAmount(request.getEstimate() != null
                                            ? request.getEstimate().getAmount() : null)
                                    .remaining(remaining)
                                    .action(actionMap)
                                    .subject(subjectMap)
                                    .build(),
                            null,
                            resolveRequestId(httpRequest),
                            resolveTraceContext(httpRequest));
                }
                // Emit budget state events from post-operation balances (transition-based)
                eventEmitter.emitBalanceEvents(response.getBalances(), tenant, actor,
                        null, null, null,
                        response.getPreRemaining(), response.getPreIsOverLimit(),
                        null,
                        resolveRequestId(httpRequest),
                        resolveTraceContext(httpRequest));
            }
        } catch (Exception e) {
            logSideEffectFailure(LOG, httpRequest, "emit reservation create events", tenant,
                    response.getReservationId(), e);
        }
        return ResponseEntity.ok(response);
    }

    /**
     * Emit {@code reservation.denied} for a live reserve that was refused with one of
     * {@link #LIVE_DENIAL_CODES}. Never throws: the denial itself must still reach the
     * client unchanged.
     */
    private void emitLiveDenialEvent(CyclesProtocolException denial, ReservationCreateRequest request,
                                     String tenant, HttpServletRequest httpRequest) {
        if (!LIVE_DENIAL_CODES.contains(denial.getErrorCode())) {
            return;
        }
        try {
            List<String> scopes = scopeDerivation.deriveScopes(request.getSubject());
            // subject and estimate are bean-validated before the repository call
            String scopePath = scopes.get(scopes.size() - 1);
            Map<String, Object> actionMap = objectMapper.convertValue(request.getAction(),
                    new com.fasterxml.jackson.core.type.TypeReference<>() {});
            Map<String, Object> subjectMap = objectMapper.convertValue(request.getSubject(),
                    new com.fasterxml.jackson.core.type.TypeReference<>() {});
            eventEmitter.emit(EventType.RESERVATION_DENIED, tenant, scopePath,
                    buildActor(httpRequest),
                    EventDataReservationDenied.builder()
                            .scope(scopePath)
                            .unit(request.getEstimate().getUnit().name())
                            .reasonCode(denial.getErrorCode().name())
                            .requestedAmount(request.getEstimate().getAmount())
                            .action(actionMap)
                            .subject(subjectMap)
                            .build(),
                    null,
                    resolveRequestId(httpRequest),
                    resolveTraceContext(httpRequest));
        } catch (Exception e) {
            logSideEffectFailure(LOG, httpRequest, "emit reservation denial event", tenant, null, e);
        }
    }

    /**
     * Effective owner tenant for a reservation-scoped mutation. Tenant-key callers ARE
     * the expected owner: the Lua script verifies ownership atomically (403 on mismatch,
     * 404 when absent), so no separate lookup round-trip is needed. Admin-on-behalf-of
     * callers have no effective tenant, so the owner is read from the reservation.
     */
    private String resolveReservationTenant(String reservationId) {
        return isAdminAuth()
                ? repository.findReservationTenantById(reservationId)
                : extractAuthTenantId();
    }

    /**
     * Spec 0.1.25.17: a scope-filtered key may only commit/release/extend reservations whose
     * scope_path matches its filter. Unrestricted keys and admin callers skip the lookup, so
     * the hot path gains no Redis round-trip. The read enforces tenant ownership (403) and
     * existence (404) exactly as the mutation would, and leaves lifecycle errors (expired,
     * finalized) to the mutation itself.
     */
    private void enforceReservationScopeFilter(String reservationId, String tenant) {
        if (!hasScopeFilter()) return;
        enforceScopeFilter(repository.findReservationScopePath(reservationId, tenant));
    }

    @GetMapping("/{reservation_id}")
    @Operation(operationId = "getReservation", summary = "Get reservation by ID")
    public ResponseEntity<ReservationDetail> get(
            @PathVariable("reservation_id") @Size(min = 1, max = 128) String reservationId,
            HttpServletRequest httpRequest) {
        requirePermission(PERM_RESERVATIONS_LIST);
        // Ownership is enforced inside the single read (null = admin, any tenant).
        String expectedTenant = isAdminAuth() ? null : extractAuthTenantId();
        logRequest(LOG, httpRequest, "GET /v1/reservations/{reservation_id}", expectedTenant, reservationId);
        // Scope authorization precedes lifecycle errors: an out-of-filter reservation is 403
        // whether or not it has expired (spec 0.1.25.17).
        if (hasScopeFilter()) {
            enforceScopeFilter(repository.findReservationScopePath(reservationId, expectedTenant));
        }
        ReservationDetail detail = repository.getReservationById(reservationId, expectedTenant);
        return ResponseEntity.ok(detail);
    }

    @PostMapping("/{reservation_id}/commit")
    @Operation(operationId = "commitReservation", summary = "Commit actual spend")
    public ResponseEntity<CommitResponse> commit(
            @PathVariable("reservation_id") @Size(min = 1, max = 128) String reservationId,
            @RequestHeader(value = "X-Idempotency-Key", required = false) String idempotencyHeader,
            @Valid @RequestBody CommitRequest request,
            HttpServletRequest httpRequest) {
        // Stash the parsed request so a lifecycle-denial `error` envelope can carry it (audit trail).
        httpRequest.setAttribute(
                io.runcycles.protocol.api.exception.GlobalExceptionHandler.EVIDENCE_REQUEST_ATTRIBUTE, request);
        requirePermission(PERM_RESERVATIONS_COMMIT);
        validateIdempotencyHeader(idempotencyHeader, request.getIdempotencyKey());
        String tenant = resolveReservationTenant(reservationId);
        logRequest(LOG, httpRequest, "POST /v1/reservations/{reservation_id}/commit", tenant, reservationId);
        enforceReservationScopeFilter(reservationId, tenant);
        CommitResponse response = repository.commitReservation(reservationId, request, tenant,
                resolveTraceId(httpRequest));
        // Idempotent replay: the original commit already emitted its events; do not re-emit.
        try {
            if (response.isIdempotentReplay()) {
                return ResponseEntity.ok(response);
            }
            Actor actor = buildActor(httpRequest);
            // Spec: emit commit_overage when committed actual > estimated amount
            // Use request.actual (not response.charged, which may be capped by ALLOW_IF_AVAILABLE)
            long requestActual = request.getActual().getAmount();
            if (response.getEstimateAmount() != null && requestActual > response.getEstimateAmount()) {
                long overage = requestActual - response.getEstimateAmount();
                eventEmitter.emit(EventType.RESERVATION_COMMIT_OVERAGE, tenant,
                        response.getScopePath(),
                        actor,
                        EventDataCommitOverage.builder()
                                .reservationId(reservationId)
                                .scope(response.getScopePath())
                                .unit(request.getActual().getUnit().name())
                                .estimatedAmount(response.getEstimateAmount())
                                .actualAmount(requestActual)
                                .overage(overage)
                                .overagePolicy(response.getOveragePolicy())
                                .debtIncurred(response.getDebtIncurred() != null
                                        ? response.getDebtIncurred() : 0L)
                                .build(),
                        null,
                        resolveRequestId(httpRequest),
                        resolveTraceContext(httpRequest));
            }
            // Emit budget state events from post-operation balances (transition-based)
            eventEmitter.emitBalanceEvents(response.getBalances(), tenant, actor,
                    reservationId, response.getOveragePolicy(),
                    response.getScopeDebtIncurred(),
                    response.getPreRemaining(), response.getPreIsOverLimit(),
                    null,
                    resolveRequestId(httpRequest),
                    resolveTraceContext(httpRequest));
        } catch (Exception e) {
            logSideEffectFailure(LOG, httpRequest, "emit reservation commit events", tenant,
                    reservationId, e);
        }
        return ResponseEntity.ok(response);
    }

    @PostMapping("/{reservation_id}/release")
    @Operation(operationId = "releaseReservation", summary = "Release reservation")
    public ResponseEntity<ReleaseResponse> release(
            @PathVariable("reservation_id") @Size(min = 1, max = 128) String reservationId,
            @RequestHeader(value = "X-Idempotency-Key", required = false) String idempotencyHeader,
            @Valid @RequestBody ReleaseRequest request,
            HttpServletRequest httpRequest) {
        // Stash the parsed request so a lifecycle-denial `error` envelope can carry it (audit trail).
        httpRequest.setAttribute(
                io.runcycles.protocol.api.exception.GlobalExceptionHandler.EVIDENCE_REQUEST_ATTRIBUTE, request);
        requirePermission(PERM_RESERVATIONS_RELEASE);
        validateIdempotencyHeader(idempotencyHeader, request.getIdempotencyKey());
        String tenant = resolveReservationTenant(reservationId);
        logRequest(LOG, httpRequest, "POST /v1/reservations/{reservation_id}/release", tenant, reservationId);
        enforceReservationScopeFilter(reservationId, tenant);
        String actorType = isAdminAuth() ? "admin_on_behalf_of" : "tenant";
        String safeReason = request.getReason() != null
                ? request.getReason().replaceAll("[\\r\\n]", " ") : null;
        AuditLogEntry auditEntry = isAdminAuth()
                ? AuditLogEntry.builder()
                    .tenantId(tenant)
                    .operation("releaseReservation")
                    .resourceType("reservation")
                    .resourceId(reservationId)
                    .status(200)
                    .sourceIp(httpRequest.getRemoteAddr())
                    .userAgent(httpRequest.getHeader("User-Agent"))
                    .requestId(resolveRequestId(httpRequest))
                    .traceId(resolveTraceId(httpRequest))
                    .metadata(java.util.Map.of(
                        "actor_type", "admin_on_behalf_of",
                        "reason", safeReason != null ? safeReason : ""))
                    .build()
                : null;
        ReleaseResponse response = repository.releaseReservation(reservationId, request, tenant, actorType,
                resolveTraceId(httpRequest), auditEntry);

        // The audit entry above is persisted atomically by release.lua. Keep a
        // structured operational log for fresh admin actions only; a replay has
        // already produced both the durable audit row and this warning.
        if (isAdminAuth() && !response.isIdempotentReplay()) {
            // Keep the structured log too — ops teams watching
            // stdout (dev, incident response) see admin actions in
            // real time without having to query the audit endpoint.
            LOG.warn("[ADMIN_ON_BEHALF_OF] releaseReservation reservation_id={} tenant={} request_id={} trace_id={} source_ip={} reason={}",
                safeLogValue(reservationId), safeLogValue(tenant), resolveRequestId(httpRequest), resolveTraceId(httpRequest),
                safeLogValue(httpRequest.getRemoteAddr()),
                safeReason != null ? safeReason : "(none)");
        }
        return ResponseEntity.ok(response);
    }

    @PostMapping("/{reservation_id}/extend")
    @Operation(operationId = "extendReservation", summary = "Extend reservation TTL")
    public ResponseEntity<ReservationExtendResponse> extend(
            @PathVariable("reservation_id") @Size(min = 1, max = 128) String reservationId,
            @RequestHeader(value = "X-Idempotency-Key", required = false) String idempotencyHeader,
            @Valid @RequestBody ReservationExtendRequest request,
            HttpServletRequest httpRequest) {
        requirePermission(PERM_RESERVATIONS_EXTEND);
        validateIdempotencyHeader(idempotencyHeader, request.getIdempotencyKey());
        String tenant = resolveReservationTenant(reservationId);
        logRequest(LOG, httpRequest, "POST /v1/reservations/{reservation_id}/extend", tenant, reservationId);
        enforceReservationScopeFilter(reservationId, tenant);
        ReservationExtendResponse response = repository.extendReservation(reservationId, request, tenant);
        return ResponseEntity.ok(response);
    }

    @GetMapping
    @Operation(operationId = "listReservations", summary = "List reservations")
    public ResponseEntity<ReservationListResponse> list(
            @RequestParam(required = false) String tenant,
            @RequestParam(value = "idempotency_key", required = false) String idempotencyKey,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String workspace,
            @RequestParam(required = false) String app,
            @RequestParam(required = false) String workflow,
            @RequestParam(required = false) String agent,
            @RequestParam(required = false) String toolset,
            @RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit,
            @RequestParam(required = false) String cursor,
            @RequestParam(value = "sort_by", required = false) String sortBy,
            @RequestParam(value = "sort_dir", required = false) String sortDir,
            @RequestParam(required = false) String from,
            @RequestParam(value = "to", required = false) String toParam,
            @RequestParam(value = "expires_from", required = false) String expiresFrom,
            @RequestParam(value = "expires_to", required = false) String expiresTo,
            @RequestParam(value = "finalized_from", required = false) String finalizedFrom,
            @RequestParam(value = "finalized_to", required = false) String finalizedTo,
            @RequestParam(value = "include", required = false) String include,
            HttpServletRequest httpRequest) {
        requirePermission(PERM_RESERVATIONS_LIST);
        // Validate status against ReservationStatus enum if provided
        if (status != null) {
            try {
                Enums.ReservationStatus.valueOf(status);
            } catch (IllegalArgumentException e) {
                throw new CyclesProtocolException(Enums.ErrorCode.INVALID_REQUEST,
                    "Invalid status filter: " + status + ". Must be one of: ACTIVE, COMMITTED, RELEASED, EXPIRED", 400);
            }
        }
        // v0.1.25.12 (cycles-protocol revision 2026-04-16): validate
        // sort_by / sort_dir at the controller boundary so clients get
        // a clean 400 INVALID_REQUEST on typos before the repo runs.
        // v0.1.25.13: delegate parsing to Enums.*.fromWire (adds @JsonValue /
        // @JsonCreator round-trip), which is case-insensitive and throws
        // IllegalArgumentException on unknown values — caught and mapped to
        // the same 400 payload as before.
        if (sortBy != null) {
            try {
                Enums.ReservationSortBy.fromWire(sortBy);
            } catch (IllegalArgumentException e) {
                throw new CyclesProtocolException(Enums.ErrorCode.INVALID_REQUEST,
                    "Invalid sort_by: " + sortBy + ". Must be one of: reservation_id, tenant, scope_path, status, reserved, created_at_ms, expires_at_ms", 400);
            }
        }
        if (sortDir != null) {
            try {
                Enums.SortDirection.fromWire(sortDir);
            } catch (IllegalArgumentException e) {
                throw new CyclesProtocolException(Enums.ErrorCode.INVALID_REQUEST,
                    "Invalid sort_dir: " + sortDir + ". Must be one of: asc, desc", 400);
            }
        }
        // cycles-protocol revision 2026-05-21: from/to ISO-8601 date-time
        // window filter on listReservations. Both are optional and additive;
        // each is parsed independently. The filter binds to created_at_ms
        // regardless of sort_by per spec. Malformed values → 400; from > to
        // → 400 before any repository work.
        Long fromMs = parseIsoToEpochMs(from, "from");
        Long toMs = parseIsoToEpochMs(toParam, "to");
        if (fromMs != null && toMs != null && fromMs > toMs) {
            throw new CyclesProtocolException(Enums.ErrorCode.INVALID_REQUEST,
                "from must be less than or equal to to (received from=" + from + ", to=" + toParam + ")", 400);
        }
        // cycles-protocol revision 2026-05-22: expires_from/expires_to bind to
        // expires_at_ms; finalized_from/finalized_to bind to finalized_at_ms.
        // Each pair validates independently with its own from > to check;
        // empty strings are treated as unset per the normative blank-string
        // carve-out in the shared TIME-RANGE FILTERS validation block.
        Long expiresFromMs = parseIsoToEpochMs(expiresFrom, "expires_from");
        Long expiresToMs = parseIsoToEpochMs(expiresTo, "expires_to");
        if (expiresFromMs != null && expiresToMs != null && expiresFromMs > expiresToMs) {
            throw new CyclesProtocolException(Enums.ErrorCode.INVALID_REQUEST,
                "expires_from must be less than or equal to expires_to (received expires_from=" + expiresFrom + ", expires_to=" + expiresTo + ")", 400);
        }
        Long finalizedFromMs = parseIsoToEpochMs(finalizedFrom, "finalized_from");
        Long finalizedToMs = parseIsoToEpochMs(finalizedTo, "finalized_to");
        if (finalizedFromMs != null && finalizedToMs != null && finalizedFromMs > finalizedToMs) {
            throw new CyclesProtocolException(Enums.ErrorCode.INVALID_REQUEST,
                "finalized_from must be less than or equal to finalized_to (received finalized_from=" + finalizedFrom + ", finalized_to=" + finalizedTo + ")", 400);
        }
        // v0.1.25.8 (cycles-protocol revision 2026-04-13): tenant param
        // semantics differ by auth type. ApiKeyAuth: optional, falls
        // back to authenticated tenant, validation-only when present.
        // AdminKeyAuth: REQUIRED as a filter (admin has no effective
        // tenant), 400 INVALID_REQUEST when missing — same semantic as
        // listBudgets / listPolicies in the governance-admin spec.
        String effectiveTenant;
        if (isAdminAuth()) {
            if (tenant == null || tenant.isBlank()) {
                throw new CyclesProtocolException(Enums.ErrorCode.INVALID_REQUEST,
                    "tenant query parameter is required when using admin key authentication", 400);
            }
            effectiveTenant = tenant;
            // No authorizeTenant() — admin can read any tenant's
            // reservations.
        } else {
            // Spec: if tenant provided it must match auth; if omitted, use auth tenant
            effectiveTenant = tenant != null ? tenant : extractAuthTenantId();
            authorizeTenant(effectiveTenant);
        }
        // cycles-protocol revision 2026-06-19 (cycles-server#201): include is a
        // comma-separated field-projection list. Unrecognized / empty tokens are
        // ignored (no 400). Projection-only — never bound to the cursor.
        Set<ReservationInclude> includeFields = ReservationInclude.parseCsv(include);
        if (LOG.isDebugEnabled()) {
            LOG.debug("GET /v1/reservations tenant={} admin={} limit={} has_cursor={} sort_by={} sort_dir={} from_ms={} to_ms={} expires_from_ms={} expires_to_ms={} finalized_from_ms={} finalized_to_ms={} include={} request_id={} trace_id={}",
                    safeLogValue(effectiveTenant), isAdminAuth(), limit, cursor != null && !cursor.isBlank(),
                    safeLogValue(sortBy), safeLogValue(sortDir), fromMs, toMs, expiresFromMs, expiresToMs,
                    finalizedFromMs, finalizedToMs, safeLogValue(includeFields), resolveRequestId(httpRequest),
                    resolveTraceId(httpRequest));
        }
        // Spec 0.1.25.17: a scope-filtered key only sees reservations inside its filter. The
        // repository applies the filter before choosing the page boundary, so neither the
        // rows nor the cursor reveal an out-of-filter reservation.
        if (hasScopeFilter()) {
            return ResponseEntity.ok(repository.listReservationsWithinScopeFilter(effectiveTenant,
                    idempotencyKey, status, workspace, app, workflow, agent, toolset, limit, cursor,
                    sortBy, sortDir, fromMs, toMs, expiresFromMs, expiresToMs, finalizedFromMs,
                    finalizedToMs, includeFields, activeScopeFilter()));
        }
        return ResponseEntity.ok(repository.listReservations(effectiveTenant, idempotencyKey,
                status, workspace, app, workflow, agent, toolset, limit, cursor, sortBy, sortDir,
                fromMs, toMs, expiresFromMs, expiresToMs, finalizedFromMs, finalizedToMs,
                includeFields));
    }

    private Long parseIsoToEpochMs(String raw, String paramName) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return Instant.parse(raw).toEpochMilli();
        } catch (DateTimeParseException e) {
            throw new CyclesProtocolException(Enums.ErrorCode.INVALID_REQUEST,
                "Invalid " + paramName + ": " + raw + " is not a valid ISO 8601 date-time", 400);
        }
    }
}
