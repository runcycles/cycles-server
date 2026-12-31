package io.runcycles.protocol.api.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.runcycles.protocol.api.auth.ApiKeyAuthentication;
import io.runcycles.protocol.api.auth.ApiKeyAuthenticationFilter;
import io.runcycles.protocol.api.contract.ContractValidationConfig;
import io.runcycles.protocol.api.exception.GlobalExceptionHandler;
import io.runcycles.protocol.data.repository.RedisReservationRepository;
import io.runcycles.protocol.data.service.ReservationExpiryService;
import io.runcycles.protocol.model.*;
import io.runcycles.protocol.model.event.EventType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import jakarta.servlet.http.HttpServletRequest;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.assertj.core.api.Assertions.assertThat;

@WebMvcTest(
        controllers = DecisionController.class,
        excludeFilters = @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE,
                classes = {ApiKeyAuthenticationFilter.class, ReservationExpiryService.class})
)
@AutoConfigureMockMvc(addFilters = false)
@Import({GlobalExceptionHandler.class, ContractValidationConfig.class})
@DisplayName("DecisionController")
class DecisionControllerTest {

    private static final String TENANT = "acme-corp";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private DecisionController controller;
    @MockitoBean private RedisReservationRepository repository;
    @MockitoBean private io.runcycles.protocol.data.service.EventEmitterService eventEmitter;
    @org.springframework.test.context.bean.override.mockito.MockitoBean private io.runcycles.protocol.data.metrics.CyclesMetrics cyclesMetrics;
    @org.springframework.test.context.bean.override.mockito.MockitoBean private io.runcycles.protocol.data.repository.EvidenceStoreReader evidenceStoreReader;
    @org.springframework.test.context.bean.override.mockito.MockitoBean private io.runcycles.protocol.data.service.EvidenceEmitter evidenceEmitter;

    @BeforeEach
    void setAuth() {
        SecurityContextHolder.getContext().setAuthentication(
                new ApiKeyAuthentication("cyc_live_test", TENANT, "key-test-001", List.of("reservations:create")));
    }

    private String decideJson(String tenant) throws Exception {
        return objectMapper.writeValueAsString(DecisionRequest.builder()
                .idempotencyKey("idem-1")
                .subject(new Subject(tenant, null, null, null, null, null, null))
                .action(new Action("test", "test", null))
                .estimate(new Amount(Enums.UnitEnum.TOKENS, 1000L))
                .build());
    }

    @Test
    void shouldReturnDecision() throws Exception {
        DecisionResponse resp = DecisionResponse.builder()
                .decision(Enums.DecisionEnum.ALLOW)
                .affectedScopes(List.of("tenant:acme-corp"))
                .build();
        when(repository.decide(any(), eq(TENANT), any())).thenReturn(resp);

        mockMvc.perform(post("/v1/decide")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(decideJson(TENANT)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("ALLOW"));
    }

    @Test
    void shouldRejectYamlBody() throws Exception {
        mockMvc.perform(post("/v1/decide")
                        .contentType(MediaType.APPLICATION_YAML)
                        .content(decideJson(TENANT))) // JSON is valid YAML too
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(header().string("Accept", org.hamcrest.Matchers.allOf(
                        org.hamcrest.Matchers.containsString("application/json"),
                        org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("yaml")))))
                .andExpect(jsonPath("$.error").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.message").value("Unsupported media type"));

        verify(repository, never()).decide(any(), any(), any());
    }

    @Test
    void shouldAnswerInJsonWhateverTheAcceptHeaderSays() throws Exception {
        when(repository.decide(any(), eq(TENANT), any())).thenReturn(DecisionResponse.builder()
                .decision(Enums.DecisionEnum.ALLOW)
                .affectedScopes(List.of("tenant:acme-corp"))
                .build());

        for (String accept : List.of("application/yaml", "application/yaml, */*;q=0.5", "application/xml",
                "application/yaml, application/json;charset=ISO-8859-1;q=0.5", "application/json;q=0", "not-a-type")) {
            mockMvc.perform(post("/v1/decide")
                            .accept(accept)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(decideJson(TENANT)))
                    .andExpect(status().isOk())
                    .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                    .andExpect(jsonPath("$.decision").value("ALLOW"));
        }
        // Spring routes this path to the same operation.
        mockMvc.perform(post(java.net.URI.create("/v%31/decide"))
                        .accept(MediaType.APPLICATION_YAML)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(decideJson(TENANT)))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON));
    }

    @Test
    void shouldSurfaceCyclesEvidenceOnDecide() throws Exception {
        String evId = "a".repeat(64);
        DecisionResponse resp = DecisionResponse.builder()
                .decision(Enums.DecisionEnum.ALLOW)
                .affectedScopes(List.of("tenant:acme-corp"))
                .cyclesEvidence(CyclesEvidenceRef.builder().evidenceId(evId)
                        .cyclesEvidenceUrl("https://cycles.example.com/v1/evidence/" + evId).build())
                .build();
        when(repository.decide(any(), eq(TENANT), any())).thenReturn(resp);

        mockMvc.perform(post("/v1/decide")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(decideJson(TENANT)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cycles_evidence.evidence_id").value(evId));
    }

    @Test
    void shouldRejectMissingSubject() throws Exception {
        String body = """
                {"idempotency_key":"k1","action":{"kind":"t","name":"t"},
                 "estimate":{"unit":"TOKENS","amount":100}}""";

        mockMvc.perform(post("/v1/decide")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest());
    }

    @Test
    void shouldRejectTenantMismatch() throws Exception {
        mockMvc.perform(post("/v1/decide")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(decideJson("other-tenant")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("FORBIDDEN"));
    }

    @Test
    void denyResponse_emitsReservationDeniedEvent() throws Exception {
        DecisionResponse resp = DecisionResponse.builder()
                .decision(Enums.DecisionEnum.DENY)
                .reasonCode(Enums.ReasonCode.DEBT_OUTSTANDING)
                .affectedScopes(List.of("tenant:" + TENANT))
                .build();
        when(repository.decide(any(), eq(TENANT), any())).thenReturn(resp);

        mockMvc.perform(post("/v1/decide")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(decideJson(TENANT)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("DENY"))
                .andExpect(jsonPath("$.reason_code").value("DEBT_OUTSTANDING"));

        verify(eventEmitter, times(1)).emit(
                eq(EventType.RESERVATION_DENIED),
                eq(TENANT),
                eq("tenant:" + TENANT),
                any(),
                any(),
                any(),
                any(),
                any());
    }

    @Test
    void denyResponse_idempotentReplay_doesNotReEmitDeniedEvent() throws Exception {
        // An idempotent replay returns the original DENY verbatim; the original request already
        // emitted RESERVATION_DENIED, so the controller must NOT re-emit on the replay.
        DecisionResponse resp = DecisionResponse.builder()
                .decision(Enums.DecisionEnum.DENY)
                .reasonCode(Enums.ReasonCode.DEBT_OUTSTANDING)
                .affectedScopes(List.of("tenant:" + TENANT))
                .idempotentReplay(true)
                .build();
        when(repository.decide(any(), eq(TENANT), any())).thenReturn(resp);

        mockMvc.perform(post("/v1/decide")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(decideJson(TENANT)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("DENY"));

        verify(eventEmitter, never()).emit(
                any(EventType.class), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void allowResponse_doesNotEmitDeniedEvent() throws Exception {
        DecisionResponse resp = DecisionResponse.builder()
                .decision(Enums.DecisionEnum.ALLOW)
                .affectedScopes(List.of("tenant:" + TENANT))
                .build();
        when(repository.decide(any(), eq(TENANT), any())).thenReturn(resp);

        mockMvc.perform(post("/v1/decide")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(decideJson(TENANT)))
                .andExpect(status().isOk());

        verify(eventEmitter, never()).emit(
                any(EventType.class), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void denyResponse_emitterThrows_swallowedAsNonBlocking() throws Exception {
        DecisionResponse resp = DecisionResponse.builder()
                .decision(Enums.DecisionEnum.DENY)
                .reasonCode(Enums.ReasonCode.DEBT_OUTSTANDING)
                .affectedScopes(List.of("tenant:" + TENANT))
                .build();
        when(repository.decide(any(), eq(TENANT), any())).thenReturn(resp);
        doThrow(new RuntimeException("event emit failed")).when(eventEmitter).emit(
                any(EventType.class), any(), any(), any(), any(), any(), any(), any());

        // Spec: event emission is non-blocking — caller still gets the DENY response.
        mockMvc.perform(post("/v1/decide")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(decideJson(TENANT)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("DENY"));
    }

    @Test
    void denialHandlesNullAndEmptyScopesReasonAndEstimate() {
        DecisionRequest request = DecisionRequest.builder()
            .idempotencyKey("direct").subject(new Subject(TENANT, null, null, null, null, null, null))
            .action(new Action("test", "test", null)).estimate(null).build();
        DecisionResponse noScopes = DecisionResponse.builder()
            .decision(Enums.DecisionEnum.DENY).affectedScopes(null).reasonCode(null).build();
        when(repository.decide(any(), eq(TENANT), any())).thenReturn(noScopes,
            DecisionResponse.builder().decision(Enums.DecisionEnum.DENY)
                .affectedScopes(List.of()).build());
        HttpServletRequest servletRequest = mock(HttpServletRequest.class);

        DecisionController target = org.springframework.test.util.AopTestUtils.getTargetObject(controller);
        assertThat(target.decide(null, request, servletRequest).getBody()).isSameAs(noScopes);
        assertThat(target.decide(null, request, servletRequest).getBody().getAffectedScopes())
            .isEmpty();
    }

    @Test
    void denyEventUsesDeepestAffectedScope() throws Exception {
        DecisionResponse resp = DecisionResponse.builder()
                .decision(Enums.DecisionEnum.DENY)
                .reasonCode(Enums.ReasonCode.BUDGET_EXCEEDED)
                .affectedScopes(List.of("tenant:" + TENANT, "tenant:" + TENANT + "/app:billing"))
                .build();
        when(repository.decide(any(), eq(TENANT), any())).thenReturn(resp);

        mockMvc.perform(post("/v1/decide")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(decideJson(TENANT)))
                .andExpect(status().isOk());

        verify(eventEmitter, times(1)).emit(
                eq(EventType.RESERVATION_DENIED), eq(TENANT),
                eq("tenant:" + TENANT + "/app:billing"),
                any(), any(), any(), any(), any());
    }

    @Test
    void decideRequiresReservationsCreatePermission() throws Exception {
        SecurityContextHolder.getContext().setAuthentication(
                new ApiKeyAuthentication("cyc_live_test", TENANT, "key-test-001", List.of("balances:read")));

        mockMvc.perform(post("/v1/decide")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(decideJson(TENANT)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("FORBIDDEN"));

        verify(repository, never()).decide(any(), any(), any());
    }
}
