package io.runcycles.protocol.api.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.runcycles.protocol.api.auth.AdminApiKeyAuthentication;
import io.runcycles.protocol.api.auth.ApiKeyAuthentication;
import io.runcycles.protocol.api.auth.ApiKeyAuthenticationFilter;
import io.runcycles.protocol.api.contract.ContractValidationConfig;
import io.runcycles.protocol.api.exception.GlobalExceptionHandler;
import io.runcycles.protocol.data.repository.RedisReservationRepository;
import io.runcycles.protocol.data.service.ReservationExpiryService;
import io.runcycles.protocol.model.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(
        controllers = {ReservationController.class, BalanceController.class, DecisionController.class,
                EventController.class},
        excludeFilters = @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE,
                classes = {ApiKeyAuthenticationFilter.class, ReservationExpiryService.class})
)
@AutoConfigureMockMvc(addFilters = false)
@Import({GlobalExceptionHandler.class, ContractValidationConfig.class})
@DisplayName("API key scope_filter in runtime controllers")
class ScopeFilterControllerTest {

    private static final String TENANT = "acme-corp";
    private static final List<String> PERMISSIONS = List.of("reservations:create", "reservations:commit",
            "reservations:release", "reservations:extend", "reservations:list", "balances:read");

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private ReservationController reservationController;
    @Autowired private BalanceController balanceController;
    @MockitoBean private RedisReservationRepository repository;
    @MockitoBean private io.runcycles.protocol.data.service.EventEmitterService eventEmitter;
    @MockitoBean private io.runcycles.protocol.data.metrics.CyclesMetrics cyclesMetrics;
    @MockitoBean private io.runcycles.protocol.data.repository.EvidenceStoreReader evidenceStoreReader;
    @MockitoBean private io.runcycles.protocol.data.service.EvidenceEmitter evidenceEmitter;

    @BeforeEach
    void scopedKey() {
        authenticate(List.of("workspace:dev"));
    }

    @AfterEach
    void clearAuth() {
        SecurityContextHolder.clearContext();
    }

    private void authenticate(List<String> scopeFilter) {
        SecurityContextHolder.getContext().setAuthentication(
                new ApiKeyAuthentication("cyc_live_test", TENANT, "key-test-001", PERMISSIONS, scopeFilter));
    }

    private String commitJson() throws Exception {
        CommitRequest req = new CommitRequest();
        req.setActual(new Amount(Enums.UnitEnum.TOKENS, 5L));
        req.setIdempotencyKey(UUID.randomUUID().toString());
        return objectMapper.writeValueAsString(req);
    }

    private String reserveJson(String workspace) throws Exception {
        Subject subject = new Subject();
        subject.setTenant(TENANT);
        subject.setWorkspace(workspace);
        ReservationCreateRequest req = new ReservationCreateRequest();
        req.setIdempotencyKey(UUID.randomUUID().toString());
        req.setSubject(subject);
        Action action = new Action();
        action.setKind("llm.completion");
        action.setName("m");
        req.setAction(action);
        req.setEstimate(new Amount(Enums.UnitEnum.TOKENS, 10L));
        return objectMapper.writeValueAsString(req);
    }

    private String decideJson(String workspace) throws Exception {
        return objectMapper.writeValueAsString(DecisionRequest.builder()
                .idempotencyKey("idem-d")
                .subject(new Subject(TENANT, workspace, null, null, null, null, null))
                .action(new Action("test", "test", null))
                .estimate(new Amount(Enums.UnitEnum.TOKENS, 10L))
                .build());
    }

    private String eventJson(String workspace) throws Exception {
        return objectMapper.writeValueAsString(EventCreateRequest.builder()
                .idempotencyKey("idem-e")
                .subject(new Subject(TENANT, workspace, null, null, null, null, null))
                .action(new Action("tool", "search", null))
                .actual(new Amount(Enums.UnitEnum.TOKENS, 5L))
                .build());
    }

    private static final String DEV_PATH = "tenant:acme-corp/workspace:dev";
    private static final String PROD_PATH = "tenant:acme-corp/workspace:prod";

    private static ReservationCreateResponse replayedReceipt(String scopePath, List<String> affected) {
        ReservationCreateResponse r = ReservationCreateResponse.builder()
                .decision(Enums.DecisionEnum.ALLOW)
                .reservationId("res_orig")
                .affectedScopes(affected)
                .scopePath(scopePath)
                .build();
        r.setIdempotentReplay(true);
        return r;
    }

    @Test
    void reserveReplayOfAnOutOfFilterReceiptIsForbidden() throws Exception {
        when(repository.createReservation(any(), eq(TENANT), any()))
                .thenReturn(replayedReceipt(PROD_PATH, List.of("tenant:acme-corp", PROD_PATH)));

        mockMvc.perform(post("/v1/reservations").contentType(MediaType.APPLICATION_JSON).content(reserveJson("dev")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("FORBIDDEN"));
    }

    @Test
    void reserveReplayFallsBackToTheAffectedScopesLeaf() throws Exception {
        when(repository.createReservation(any(), eq(TENANT), any()))
                .thenReturn(replayedReceipt(null, List.of("tenant:acme-corp", DEV_PATH)));

        mockMvc.perform(post("/v1/reservations").contentType(MediaType.APPLICATION_JSON).content(reserveJson("dev")))
                .andExpect(status().isOk());
    }

    @Test
    void decideReplayOfAnOutOfFilterReceiptIsForbidden() throws Exception {
        DecisionResponse resp = DecisionResponse.builder().decision(Enums.DecisionEnum.ALLOW)
                .affectedScopes(List.of("tenant:acme-corp", PROD_PATH)).build();
        resp.setIdempotentReplay(true);
        when(repository.decide(any(), eq(TENANT), any())).thenReturn(resp);

        mockMvc.perform(post("/v1/decide").contentType(MediaType.APPLICATION_JSON).content(decideJson("dev")))
                .andExpect(status().isForbidden());
    }

    @Test
    void decideReplayWithoutAnyScopeFailsClosed() throws Exception {
        DecisionResponse resp = DecisionResponse.builder().decision(Enums.DecisionEnum.ALLOW).build();
        resp.setIdempotentReplay(true);
        when(repository.decide(any(), eq(TENANT), any())).thenReturn(resp);

        mockMvc.perform(post("/v1/decide").contentType(MediaType.APPLICATION_JSON).content(decideJson("dev")))
                .andExpect(status().isForbidden());
    }

    @Test
    void eventReplayChecksTheStoredEventScope() throws Exception {
        EventCreateResponse resp = EventCreateResponse.builder()
                .status(Enums.EventStatus.APPLIED).eventId("orig").build();
        resp.setIdempotentReplay(true);
        when(repository.createEvent(any(), eq(TENANT))).thenReturn(resp);

        when(repository.findEventScopePath("orig", TENANT)).thenReturn(PROD_PATH);
        mockMvc.perform(post("/v1/events").contentType(MediaType.APPLICATION_JSON).content(eventJson("dev")))
                .andExpect(status().isForbidden());

        when(repository.findEventScopePath("orig", TENANT)).thenReturn(null);
        mockMvc.perform(post("/v1/events").contentType(MediaType.APPLICATION_JSON).content(eventJson("dev")))
                .andExpect(status().isForbidden());

        when(repository.findEventScopePath("orig", TENANT)).thenReturn(DEV_PATH);
        mockMvc.perform(post("/v1/events").contentType(MediaType.APPLICATION_JSON).content(eventJson("dev")))
                .andExpect(status().isCreated());
    }

    @Test
    void unrecoverableEventReplayIsAuthorizedAgainstTheStoredScope() throws Exception {
        when(repository.createEvent(any(), eq(TENANT)))
                .thenThrow(new io.runcycles.protocol.data.exception.ReplayUnavailableException("gone", "orig"));

        // Stored scope outside the filter, or unknown: 403.
        when(repository.findEventScopePath("orig", TENANT)).thenReturn(PROD_PATH);
        mockMvc.perform(post("/v1/events").contentType(MediaType.APPLICATION_JSON).content(eventJson("dev")))
                .andExpect(status().isForbidden());
        when(repository.findEventScopePath("orig", TENANT)).thenReturn(null);
        mockMvc.perform(post("/v1/events").contentType(MediaType.APPLICATION_JSON).content(eventJson("dev")))
                .andExpect(status().isForbidden());

        // Stored scope permitted: the existing 500 and its do-not-retry message survive.
        when(repository.findEventScopePath("orig", TENANT)).thenReturn(DEV_PATH);
        mockMvc.perform(post("/v1/events").contentType(MediaType.APPLICATION_JSON).content(eventJson("dev")))
                .andExpect(status().isInternalServerError());

        authenticate(null);
        mockMvc.perform(post("/v1/events").contentType(MediaType.APPLICATION_JSON).content(eventJson("dev")))
                .andExpect(status().isInternalServerError());
    }

    @Test
    void eventReplayForAnUnrestrictedKeySkipsTheLookup() throws Exception {
        authenticate(null);
        EventCreateResponse resp = EventCreateResponse.builder()
                .status(Enums.EventStatus.APPLIED).eventId("orig").build();
        resp.setIdempotentReplay(true);
        when(repository.createEvent(any(), eq(TENANT))).thenReturn(resp);

        mockMvc.perform(post("/v1/events").contentType(MediaType.APPLICATION_JSON).content(eventJson("prod")))
                .andExpect(status().isCreated());
        verify(repository, never()).findEventScopePath(any(), any());
    }

    @Test
    void replayHelperIgnoresFreshResponses() {
        new Probe().enforceReplayScopeFilter(false, PROD_PATH, null);
    }

    private static CommitResponse committed() {
        return CommitResponse.builder()
                .status(Enums.CommitStatus.COMMITTED)
                .charged(new Amount(Enums.UnitEnum.TOKENS, 5L))
                .build();
    }

    @Test
    void commitOutsideFilterIsRejectedBeforeTheMutation() throws Exception {
        when(repository.findReservationScopePath("res_1", TENANT)).thenReturn("tenant:acme-corp/workspace:prod");

        mockMvc.perform(post("/v1/reservations/res_1/commit")
                        .contentType(MediaType.APPLICATION_JSON).content(commitJson()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("FORBIDDEN"))
                // The denial must not echo the protected scope path.
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("workspace:prod"))));
        verify(repository, never()).commitReservation(any(), any(), any(), any());
    }

    @Test
    void commitInsideFilterProceeds() throws Exception {
        when(repository.findReservationScopePath("res_1", TENANT)).thenReturn("tenant:acme-corp/workspace:dev");
        when(repository.commitReservation(eq("res_1"), any(), any(), any())).thenReturn(committed());

        mockMvc.perform(post("/v1/reservations/res_1/commit")
                        .contentType(MediaType.APPLICATION_JSON).content(commitJson()))
                .andExpect(status().isOk());
    }

    @Test
    void unrestrictedKeySkipsTheScopeLookup() throws Exception {
        authenticate(List.of());
        when(repository.commitReservation(eq("res_1"), any(), any(), any())).thenReturn(committed());

        mockMvc.perform(post("/v1/reservations/res_1/commit")
                        .contentType(MediaType.APPLICATION_JSON).content(commitJson()))
                .andExpect(status().isOk());
        verify(repository, never()).findReservationScopePath(any(), any());
    }

    @Test
    void adminOnBehalfOfIsNotRestricted() throws Exception {
        SecurityContextHolder.getContext().setAuthentication(new AdminApiKeyAuthentication("admin-key"));
        when(repository.findReservationTenantById("res_1")).thenReturn(TENANT);
        when(repository.commitReservation(eq("res_1"), any(), any(), any())).thenReturn(committed());

        mockMvc.perform(post("/v1/reservations/res_1/commit")
                        .contentType(MediaType.APPLICATION_JSON).content(commitJson()))
                .andExpect(status().isOk());
        verify(repository, never()).findReservationScopePath(any(), any());
    }

    @Test
    void getChecksScopeBeforeLifecycleErrors() throws Exception {
        when(repository.findReservationScopePath("res_9", TENANT)).thenReturn("tenant:acme-corp/workspace:prod");

        mockMvc.perform(get("/v1/reservations/res_9"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("FORBIDDEN"));
        // The detail read (which raises 410 for EXPIRED) never runs for a denied scope.
        verify(repository, never()).getReservationById(any(), any());
    }

    @Test
    void getForUnrestrictedKeySkipsTheScopeLookup() throws Exception {
        authenticate(null);
        when(repository.getReservationById("res_9", TENANT))
                .thenThrow(io.runcycles.protocol.data.exception.CyclesProtocolException.reservationExpired());

        mockMvc.perform(get("/v1/reservations/res_9")).andExpect(status().isGone());
        verify(repository, never()).findReservationScopePath(any(), any());
    }

    @Test
    void reserveOutsideFilterNeverReachesTheRepository() throws Exception {
        mockMvc.perform(post("/v1/reservations")
                        .contentType(MediaType.APPLICATION_JSON).content(reserveJson("prod")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("FORBIDDEN"));
        verify(repository, never()).createReservation(any(), any(), any());
    }

    @Test
    void releaseAndExtendOutsideFilterAreRejected() throws Exception {
        when(repository.findReservationScopePath("res_2", TENANT)).thenReturn("tenant:acme-corp/workspace:prod");
        String release = "{\"idempotency_key\":\"" + UUID.randomUUID() + "\"}";
        String extend = "{\"idempotency_key\":\"" + UUID.randomUUID() + "\",\"extend_by_ms\":1000}";

        mockMvc.perform(post("/v1/reservations/res_2/release")
                        .contentType(MediaType.APPLICATION_JSON).content(release))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/v1/reservations/res_2/extend")
                        .contentType(MediaType.APPLICATION_JSON).content(extend))
                .andExpect(status().isForbidden());
        verify(repository, never()).releaseReservation(any(), any(), any(), any(), any(), any());
        verify(repository, never()).extendReservation(any(), any(), any());
    }

    @Test
    void listPassesTheKeyFilterToTheRepository() throws Exception {
        ReservationListResponse page = ReservationListResponse.builder()
                .reservations(List.of()).hasMore(false).build();
        when(repository.listReservationsWithinScopeFilter(eq(TENANT), any(), any(), any(), any(), any(), any(),
                any(), anyInt(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                eq(List.of("workspace:dev")))).thenReturn(page);

        mockMvc.perform(get("/v1/reservations").param("tenant", TENANT)).andExpect(status().isOk());
        verify(repository, never()).listReservations(any(), any(), any(), any(), any(), any(), any(), any(),
                anyInt(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void listForUnrestrictedKeyUsesThePlainQuery() throws Exception {
        authenticate(List.of());
        ReservationListResponse page = ReservationListResponse.builder()
                .reservations(List.of()).hasMore(false).build();
        when(repository.listReservations(eq(TENANT), any(), any(), any(), any(), any(), any(), any(), anyInt(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(page);

        mockMvc.perform(get("/v1/reservations").param("tenant", TENANT)).andExpect(status().isOk());
        verify(repository, never()).listReservationsWithinScopeFilter(any(), any(), any(), any(), any(), any(),
                any(), any(), anyInt(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void balancesPassTheKeyFilterToTheRepository() throws Exception {
        BalanceResponse resp = BalanceResponse.builder().balances(List.of()).hasMore(false).build();
        when(repository.getBalancesWithinScopeFilter(eq(TENANT), any(), any(), any(), any(), any(), anyBoolean(),
                anyInt(), any(), eq(List.of("workspace:dev")))).thenReturn(resp);

        mockMvc.perform(get("/v1/balances").param("tenant", TENANT)).andExpect(status().isOk());
        verify(repository, never()).getBalances(any(), any(), any(), any(), any(), any(), anyBoolean(), anyInt(), any());
    }

    /** Exercises the BaseController helpers directly for branches the endpoints cannot reach. */
    private static final class Probe extends BaseController {}

    @Test
    void helpersTreatMissingAuthAsUnrestricted() {
        Probe probe = new Probe();
        SecurityContextHolder.clearContext();
        assertThat(probe.activeScopeFilter()).isEmpty();
        assertThat(probe.hasScopeFilter()).isFalse();
        probe.enforceScopeFilter("tenant:x/workspace:prod");
    }

    @Test
    void helpersEnforceForAScopedKey() {
        Probe probe = new Probe();
        probe.enforceScopeFilter("tenant:acme-corp/workspace:dev");
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> probe.enforceScopeFilter("tenant:acme-corp/workspace:prod"))
                .isInstanceOf(io.runcycles.protocol.data.exception.CyclesProtocolException.class)
                .hasFieldOrPropertyWithValue("errorCode", Enums.ErrorCode.FORBIDDEN);
        Subject dev = new Subject();
        dev.setTenant(TENANT);
        dev.setWorkspace("dev");
        probe.enforceSubjectScopeFilter(dev);
    }

    @Test
    void allNullFilterDeniesEverything() {
        authenticate(java.util.Collections.singletonList(null));
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> new Probe().enforceScopeFilter("tenant:acme-corp/workspace:dev"))
                .hasFieldOrPropertyWithValue("errorCode", Enums.ErrorCode.FORBIDDEN);
    }

    @Test
    void balancesForUnrestrictedKeyAreUntouched() {
        authenticate(null);
        BalanceResponse resp = BalanceResponse.builder().balances(List.of()).hasMore(false).build();
        when(repository.getBalances(eq(TENANT), any(), any(), any(), any(), any(), anyBoolean(), anyInt(), any()))
                .thenReturn(resp);
        assertThat(balanceController.query(TENANT, null, null, null, null, null, false, 50, null, null).getBody())
                .isSameAs(resp);
    }
}
