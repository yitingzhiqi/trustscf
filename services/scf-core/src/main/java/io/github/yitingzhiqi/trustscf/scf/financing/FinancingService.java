package io.github.yitingzhiqi.trustscf.scf.financing;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import io.github.yitingzhiqi.trustscf.scf.ScfErrorCode;
import io.github.yitingzhiqi.trustscf.scf.ScfProperties;
import io.github.yitingzhiqi.trustscf.scf.command.CommandExecutor;
import io.github.yitingzhiqi.trustscf.scf.command.CommandExecutor.Result;
import io.github.yitingzhiqi.trustscf.scf.command.CommandLog;
import io.github.yitingzhiqi.trustscf.scf.financing.Financing.Status;
import io.github.yitingzhiqi.trustscf.scf.outbox.LedgerOutboxRepository;
import io.github.yitingzhiqi.trustscf.scf.receivable.Receivable;
import io.github.yitingzhiqi.trustscf.scf.receivable.ReceivableService;
import io.github.yitingzhiqi.trustscf.scf.receivable.ReceivableStatus;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** Financing commands share the parent receivable's credit and transaction lock. */
@Service
public class FinancingService {

    private static final String APPLY = "FINANCING_APPLY";
    private static final String APPROVE = "FINANCING_APPROVE";
    private static final String REJECT = "FINANCING_REJECT";
    private static final String PREPARE = "FINANCING_PREPARE_DISBURSEMENT";
    private static final String CONFIRM = "FINANCING_CONFIRM_DISBURSEMENT";
    private static final String SETTLE = "FINANCING_SETTLE";
    private static final String BEARER_PREFIX = "Bearer ";
    private static final BigDecimal MAX_AMOUNT = new BigDecimal("9999999999999999.99");
    private static final DateTimeFormatter EVENT_TIME = new DateTimeFormatterBuilder()
            .appendInstant(3).toFormatter(Locale.ROOT);

    private final FinancingRepository financings;
    private final ReceivableService receivables;
    private final LedgerOutboxRepository outbox;
    private final CommandExecutor commands;
    private final Clock clock;
    private final Duration confirmationTtl;
    private final byte[] operatorToken;

    FinancingService(FinancingRepository financings, ReceivableService receivables, LedgerOutboxRepository outbox,
            CommandExecutor commands, Clock clock, ScfProperties properties,
            @Value("${trustscf.scf.financing.operator-token:}") String operatorToken) {
        this.financings = financings;
        this.receivables = receivables;
        this.outbox = outbox;
        this.commands = commands;
        this.clock = clock;
        this.confirmationTtl = properties.financing().confirmationTtl();
        this.operatorToken = operatorToken.isBlank() ? new byte[0] : operatorToken.getBytes(StandardCharsets.UTF_8);
        if (this.operatorToken.length > 0 && this.operatorToken.length < 32) {
            throw new IllegalArgumentException("The disbursement operator token must have at least 32 bytes");
        }
    }

    public Result apply(String requestId, long receivableId, String applicationRef, BigDecimal amount) {
        if (amount == null || amount.signum() <= 0 || amount.compareTo(MAX_AMOUNT) > 0
                || amount.stripTrailingZeros().scale() > 2) {
            throw new BusinessException(ScfErrorCode.INVALID_FINANCING_AMOUNT);
        }
        var principal = amount.setScale(2, RoundingMode.UNNECESSARY);
        long id = IdWorker.getId();
        return commands.execute(requestId, APPLY, id, CommandLog.fingerprint(APPLY, receivableId, applicationRef,
                principal), () -> {
                    boolean reserved = financings.reserve(receivableId, principal);
                    if (financings.applicationExists(receivableId, applicationRef)) {
                        throw new BusinessException(ScfErrorCode.DUPLICATE_FINANCING_APPLICATION);
                    }
                    var status = receivables.find(receivableId).getStatus();
                    if (!reserved) {
                        if (status != ReceivableStatus.CONFIRMED && status != ReceivableStatus.FINANCING_REQUESTED
                                && status != ReceivableStatus.FINANCED) {
                            throw new BusinessException(ScfErrorCode.ILLEGAL_TRANSITION);
                        }
                        throw new BusinessException(ScfErrorCode.INSUFFICIENT_FINANCING_CREDIT);
                    }
                    Instant now = now();
                    financings.insert(id, receivableId, applicationRef, principal, now);
                    if (status == ReceivableStatus.CONFIRMED) {
                        receivables.transition(receivableId, ReceivableStatus.FINANCING_REQUESTED);
                    }
                });
    }

    public Result approve(String requestId, long receivableId, long id) {
        return commands.execute(requestId, APPROVE, id, CommandLog.fingerprint(APPROVE, receivableId, id), () -> {
            requireStatus(lockFinancing(receivableId, id), Status.REQUESTED);
            financings.changeStatus(id, Status.APPROVED, now());
        });
    }

    public Result reject(String requestId, long receivableId, long id) {
        return commands.execute(requestId, REJECT, id, CommandLog.fingerprint(REJECT, receivableId, id), () -> {
            var financing = lockFinancing(receivableId, id);
            if (!financing.status().canReject()) {
                throw new BusinessException(ScfErrorCode.ILLEGAL_TRANSITION);
            }
            Instant now = now();
            financings.changeStatus(id, Status.REJECTED, now);
            financings.release(receivableId, financing.amount());
            closeReceivableIfNoOpenFinancings(receivableId);
        });
    }

    public Result prepareDisbursement(String requestId, long receivableId, long id) {
        long confirmationId = IdWorker.getId();
        return commands.execute(requestId, PREPARE, confirmationId, CommandLog.fingerprint(PREPARE, receivableId, id),
                () -> {
                    var financing = lockFinancing(receivableId, id);
                    Instant now = now();
                    if (financing.status() == Status.PENDING_CONFIRMATION) {
                        var current = findConfirmation(id, financing.currentConfirmationId());
                        if (now.isBefore(current.expiresAt())) {
                            throw new BusinessException(ScfErrorCode.DISBURSEMENT_CONFIRMATION_PENDING);
                        }
                    } else {
                        requireStatus(financing, Status.APPROVED);
                    }
                    Instant expiresAt = now.plus(confirmationTtl).truncatedTo(ChronoUnit.MILLIS);
                    financings.prepare(new DisbursementConfirmation(confirmationId, id, expiresAt), now);
                });
    }

    public Result confirmDisbursement(String requestId, long receivableId, long id, long confirmationId,
            String authorization) {
        requireOperator(authorization);
        return commands.execute(requestId, CONFIRM, id, CommandLog.fingerprint(CONFIRM, receivableId, id,
                confirmationId), () -> {
                    var financing = lockFinancing(receivableId, id);
                    if (financing.status() != Status.PENDING_CONFIRMATION
                            || financing.currentConfirmationId() != confirmationId) {
                        throw new BusinessException(ScfErrorCode.DISBURSEMENT_CONFIRMATION_REQUIRED);
                    }
                    Instant now = now();
                    if (!now.isBefore(findConfirmation(id, confirmationId).expiresAt())) {
                        throw new BusinessException(ScfErrorCode.DISBURSEMENT_CONFIRMATION_EXPIRED);
                    }
                    financings.changeStatus(id, Status.DISBURSED, now);
                    var receivable = receivables.find(receivableId);
                    if (receivable.getStatus() == ReceivableStatus.FINANCING_REQUESTED) {
                        receivables.transition(receivableId, ReceivableStatus.FINANCED);
                    }
                    recordEvent(financing, receivable, Status.DISBURSED, now);
                });
    }

    public Result settle(String requestId, long receivableId, long id) {
        return commands.execute(requestId, SETTLE, id, CommandLog.fingerprint(SETTLE, receivableId, id), () -> {
            var financing = lockFinancing(receivableId, id);
            requireStatus(financing, Status.DISBURSED);
            Instant now = now();
            financings.changeStatus(id, Status.SETTLED, now);
            recordEvent(financing, receivables.find(receivableId), Status.SETTLED, now);
            closeReceivableIfNoOpenFinancings(receivableId);
        });
    }

    public Financing find(long receivableId, long id) {
        return financings.find(receivableId, id)
                .orElseThrow(() -> new BusinessException(ScfErrorCode.FINANCING_NOT_FOUND));
    }

    public DisbursementConfirmation findConfirmation(long financingId, long id) {
        return financings.findConfirmation(financingId, id)
                .orElseThrow(() -> new BusinessException(ScfErrorCode.DISBURSEMENT_CONFIRMATION_NOT_FOUND));
    }

    private Financing lockFinancing(long receivableId, long id) {
        if (!financings.lockReceivable(receivableId)) {
            throw new BusinessException(ScfErrorCode.RECEIVABLE_NOT_FOUND);
        }
        return find(receivableId, id);
    }

    private void closeReceivableIfNoOpenFinancings(long receivableId) {
        if (!financings.hasOpenFinancings(receivableId)) {
            var status = receivables.find(receivableId).getStatus();
            receivables.transition(receivableId, status == ReceivableStatus.FINANCED
                    ? ReceivableStatus.SETTLED : ReceivableStatus.CONFIRMED);
        }
    }

    /** The versioned payload is retained with its digest in the outbox (ADR-0006). */
    private void recordEvent(Financing financing, Receivable receivable, Status event, Instant now) {
        String financingNo = Financing.numberFor(financing.id());
        String canonicalEvent = String.join("\n", "trustscf.financing.v1", event.name(), financingNo,
                receivable.getReceivableNo(), financing.amount().setScale(2, RoundingMode.UNNECESSARY).toPlainString(),
                receivable.getCurrency(), financing.currentConfirmationId().toString(), EVENT_TIME.format(now));
        outbox.insertAnchor(financingNo + ":" + event.name(), canonicalEvent, now);
    }

    private static void requireStatus(Financing financing, Status expected) {
        if (financing.status() != expected) {
            throw new BusinessException(ScfErrorCode.ILLEGAL_TRANSITION);
        }
    }

    private void requireOperator(String authorization) {
        if (operatorToken.length == 0 || authorization == null
                || !authorization.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())
                || !MessageDigest.isEqual(operatorToken,
                        authorization.substring(BEARER_PREFIX.length()).getBytes(StandardCharsets.UTF_8))) {
            throw new BusinessException(CommonErrorCode.FORBIDDEN);
        }
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS);
    }
}
