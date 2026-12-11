package io.github.yitingzhiqi.trustscf.scf.financing;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import io.github.yitingzhiqi.trustscf.scf.CommandsRunInline;
import io.github.yitingzhiqi.trustscf.scf.ScfErrorCode;
import io.github.yitingzhiqi.trustscf.scf.ScfProperties;
import io.github.yitingzhiqi.trustscf.scf.financing.Financing.Status;
import io.github.yitingzhiqi.trustscf.scf.outbox.LedgerOutboxRepository;
import io.github.yitingzhiqi.trustscf.scf.receivable.Receivable;
import io.github.yitingzhiqi.trustscf.scf.receivable.ReceivableService;
import io.github.yitingzhiqi.trustscf.scf.receivable.ReceivableStatus;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class FinancingServiceTest {

    private static final long RECEIVABLE_ID = 10;
    private static final long FINANCING_ID = 20;
    private static final long CONFIRMATION_ID = 30;
    private static final BigDecimal PRINCIPAL = new BigDecimal("25.00");
    private static final Instant DEADLINE = Instant.parse("2026-12-09T00:05:00Z");
    private static final String OPERATOR_TOKEN = UUID.randomUUID().toString().substring(0, 32);

    private final FinancingRepository financings = mock(FinancingRepository.class);
    private final ReceivableService receivables = mock(ReceivableService.class);
    private final LedgerOutboxRepository outbox = mock(LedgerOutboxRepository.class);

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void blankOperatorConfigurationDisablesConfirmation(String configuredToken) {
        var service = serviceAt(DEADLINE, configuredToken);

        assertForbidden(service, "Bearer " + OPERATOR_TOKEN);
        verifyNoInteractions(financings, receivables, outbox);
    }

    @Test
    void operatorTokenShorterThanThirtyTwoBytesFailsConfiguration() {
        assertThatThrownBy(() -> serviceAt(DEADLINE, OPERATOR_TOKEN.substring(1)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("at least 32 bytes");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "Basic", "Bearer "})
    void missingOrMalformedCredentialsAreForbidden(String authorization) {
        assertForbidden(serviceAt(DEADLINE, OPERATOR_TOKEN), authorization);
        verifyNoInteractions(financings, receivables, outbox);
    }

    @Test
    void wrongSchemeAndSameLengthWrongTokenAreForbidden() {
        var service = serviceAt(DEADLINE, OPERATOR_TOKEN);
        String wrongToken = (OPERATOR_TOKEN.startsWith("a") ? "b" : "a") + OPERATOR_TOKEN.substring(1);

        assertForbidden(service, "Basic " + OPERATOR_TOKEN);
        assertForbidden(service, "Bearer " + wrongToken);
        verifyNoInteractions(financings, receivables, outbox);
    }

    @Test
    void matchingBearerTokenCanDisburseOneMillisecondBeforeDeadline() {
        Instant now = DEADLINE.minusMillis(1);
        var service = serviceAt(now, OPERATOR_TOKEN);
        pendingConfirmation();
        receivable(ReceivableStatus.FINANCING_REQUESTED);

        service.confirmDisbursement("req-confirm", RECEIVABLE_ID, FINANCING_ID, CONFIRMATION_ID,
                "bEaReR " + OPERATOR_TOKEN);

        verify(financings).changeStatus(FINANCING_ID, Status.DISBURSED, now);
        verify(receivables).transition(RECEIVABLE_ID, ReceivableStatus.FINANCED);
        verify(outbox).insertAnchor(eq("FIN-20:DISBURSED"), anyString(), eq(now));
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 1})
    void confirmationAtOrAfterDeadlineIsExpired(long millisAfterDeadline) {
        var service = serviceAt(DEADLINE.plusMillis(millisAfterDeadline), OPERATOR_TOKEN);
        pendingConfirmation();

        assertThatThrownBy(() -> service.confirmDisbursement("req-confirm", RECEIVABLE_ID, FINANCING_ID,
                CONFIRMATION_ID, "Bearer " + OPERATOR_TOKEN))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ScfErrorCode.DISBURSEMENT_CONFIRMATION_EXPIRED);
        verify(financings, never()).changeStatus(eq(FINANCING_ID), any(), any());
        verifyNoInteractions(receivables, outbox);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = {99})
    void missingOrDifferentConfirmationIdRequiresMatchingPreparation(Long currentId) {
        var service = serviceAt(DEADLINE.minusMillis(1), OPERATOR_TOKEN);
        storedFinancing(Status.PENDING_CONFIRMATION, currentId);

        assertThatThrownBy(() -> service.confirmDisbursement("req-confirm", RECEIVABLE_ID, FINANCING_ID,
                CONFIRMATION_ID, "Bearer " + OPERATOR_TOKEN))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ScfErrorCode.DISBURSEMENT_CONFIRMATION_REQUIRED);
        verify(financings, never()).findConfirmation(FINANCING_ID, CONFIRMATION_ID);
        verify(financings, never()).changeStatus(eq(FINANCING_ID), any(), any());
        verifyNoInteractions(receivables, outbox);
    }

    @ParameterizedTest
    @CsvSource({"FINANCING_REQUESTED, CONFIRMED", "FINANCED, SETTLED"})
    void rejectingTheLastOpenFinancingClosesTheReceivableAccordingToItsHistory(
            ReceivableStatus previous, ReceivableStatus next) {
        var service = serviceAt(DEADLINE, OPERATOR_TOKEN);
        storedFinancing(Status.REQUESTED, null);
        receivable(previous);

        service.reject("req-reject", RECEIVABLE_ID, FINANCING_ID);

        verify(financings).changeStatus(FINANCING_ID, Status.REJECTED, DEADLINE);
        verify(financings).release(RECEIVABLE_ID, PRINCIPAL);
        verify(receivables).transition(RECEIVABLE_ID, next);
        verifyNoInteractions(outbox);
    }

    @Test
    void settlementClosesTheLastFinancingAndAnchorsTheEvent() {
        var service = serviceAt(DEADLINE, OPERATOR_TOKEN);
        storedFinancing(Status.DISBURSED, CONFIRMATION_ID);
        receivable(ReceivableStatus.FINANCED);

        service.settle("req-settle", RECEIVABLE_ID, FINANCING_ID);

        verify(financings).changeStatus(FINANCING_ID, Status.SETTLED, DEADLINE);
        verify(receivables).transition(RECEIVABLE_ID, ReceivableStatus.SETTLED);
        verify(outbox).insertAnchor(eq("FIN-20:SETTLED"), anyString(), eq(DEADLINE));
    }

    @Test
    void rejectingOneOfSeveralOpenFinancingsLeavesTheReceivableOpen() {
        var service = serviceAt(DEADLINE, OPERATOR_TOKEN);
        storedFinancing(Status.APPROVED, null);
        when(financings.hasOpenFinancings(RECEIVABLE_ID)).thenReturn(true);

        service.reject("req-reject", RECEIVABLE_ID, FINANCING_ID);

        verify(financings).hasOpenFinancings(RECEIVABLE_ID);
        verifyNoInteractions(receivables, outbox);
    }

    private FinancingService serviceAt(Instant now, String token) {
        var props = new ScfProperties(null, null, new ScfProperties.Financing(Duration.ofMinutes(5)), null);
        return new FinancingService(financings, receivables, outbox, CommandsRunInline.create(),
                Clock.fixed(now, ZoneOffset.UTC), props, token);
    }

    private static void assertForbidden(FinancingService service, String authorization) {
        assertThatThrownBy(() -> service.confirmDisbursement("req-confirm", RECEIVABLE_ID, FINANCING_ID,
                CONFIRMATION_ID, authorization))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(CommonErrorCode.FORBIDDEN);
    }

    private void pendingConfirmation() {
        storedFinancing(Status.PENDING_CONFIRMATION, CONFIRMATION_ID);
        when(financings.findConfirmation(FINANCING_ID, CONFIRMATION_ID))
                .thenReturn(Optional.of(new DisbursementConfirmation(CONFIRMATION_ID, FINANCING_ID, DEADLINE)));
    }

    private void storedFinancing(Status status, Long confirmationId) {
        when(financings.lockReceivable(RECEIVABLE_ID)).thenReturn(true);
        when(financings.find(RECEIVABLE_ID, FINANCING_ID)).thenReturn(Optional.of(new Financing(FINANCING_ID,
                RECEIVABLE_ID, "APP-1", PRINCIPAL, status, confirmationId, Instant.EPOCH, Instant.EPOCH)));
    }

    private void receivable(ReceivableStatus status) {
        var receivable = new Receivable();
        receivable.setReceivableNo("RCV-10");
        receivable.setCurrency("CNY");
        receivable.setStatus(status);
        when(receivables.find(RECEIVABLE_ID)).thenReturn(receivable);
    }
}
