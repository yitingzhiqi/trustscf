package io.github.yitingzhiqi.trustscf.scf.financing;

import java.time.Instant;

public record DisbursementConfirmation(long id, long financingId, Instant expiresAt) {
}
