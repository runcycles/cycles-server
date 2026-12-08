package io.runcycles.protocol.api.controller;

import io.runcycles.protocol.data.repository.RedisReservationRepository;
import io.runcycles.protocol.data.service.EventEmitterService;
import io.runcycles.protocol.model.*;
import io.runcycles.protocol.model.event.*;
import io.swagger.v3.oas.annotations.*;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.slf4j.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

/** Cycles Protocol v0.1.25 - Event Controller */
@RestController
@RequestMapping("/v1/events")
@Tag(name = "Events")
@Validated
public class EventController extends BaseController {
    private static final Logger LOG = LoggerFactory.getLogger(EventController.class);

    @Autowired
    private RedisReservationRepository repository;

    @Autowired
    private EventEmitterService eventEmitter;

    @PostMapping
    @Operation(operationId = "createEvent", summary = "Record a direct debit event without reservation")
    public ResponseEntity<EventCreateResponse> create(
            @RequestHeader(value = "X-Idempotency-Key", required = false) String idempotencyHeader,
            @Valid @RequestBody EventCreateRequest request,
            HttpServletRequest httpRequest) {
        logRequest(LOG, httpRequest, "POST /v1/events",
                request.getSubject() != null ? request.getSubject().getTenant() : null);
        // A direct-debit event claims AND spends budget in one call - the equivalent of
        // reserve + commit - so the key must hold both permissions.
        requirePermission(PERM_RESERVATIONS_CREATE, PERM_RESERVATIONS_COMMIT);
        validateSubject(request.getSubject());
        validateIdempotencyHeader(idempotencyHeader, request.getIdempotencyKey());
        // Spec: validate subject.tenant against auth, but effective tenant always comes from auth context
        authorizeTenant(request.getSubject().getTenant());
        enforceSubjectScopeFilter(request.getSubject());
        String tenant = extractAuthTenantId();
        EventCreateResponse response;
        try {
            response = repository.createEvent(request, tenant);
        } catch (io.runcycles.protocol.data.exception.ReplayUnavailableException unavailable) {
            // Authorize against the original event's stored scope before the 500; when it
            // cannot be read, a scoped key fails closed with 403.
            if (hasScopeFilter()) {
                enforceReplayScopeFilter(true,
                        repository.findEventScopePath(unavailable.getOriginalId(), tenant), null);
            }
            throw unavailable;
        }
        if (response.isIdempotentReplay() && hasScopeFilter()) {
            enforceReplayScopeFilter(true, repository.findEventScopePath(response.getEventId(), tenant), null);
        }
        try {
            if (response.isIdempotentReplay()) {
                return ResponseEntity.status(HttpStatus.CREATED).body(response);
            }
            Actor actor = buildActor(httpRequest);
            // The policy actually applied: the request value, else the budget or tenant
            // default event.lua resolved (NOT a hardcoded ALLOW_IF_AVAILABLE).
            String policy = response.getOveragePolicy() != null
                    ? response.getOveragePolicy() : "ALLOW_IF_AVAILABLE";
            eventEmitter.emitBalanceEvents(response.getBalances(), tenant, actor,
                    null, policy, response.getScopeDebtIncurred(),
                    response.getPreRemaining(), response.getPreIsOverLimit(),
                    null,
                    resolveRequestId(httpRequest),
                    resolveTraceContext(httpRequest));
        } catch (Exception e) {
            logSideEffectFailure(LOG, httpRequest, "emit event budget state events", tenant, null, e);
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }
}
