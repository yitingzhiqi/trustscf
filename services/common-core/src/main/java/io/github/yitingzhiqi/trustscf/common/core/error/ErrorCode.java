package io.github.yitingzhiqi.trustscf.common.core.error;

/**
 * A stable, machine-readable error identifier shared by every service.
 *
 * <p>Codes look like {@code DOMAIN.NAME} (for example {@code COMMON.VALIDATION_FAILED} or
 * {@code SCF.RECEIVABLE_STATE_CONFLICT}). Clients branch on {@link #code()}, never on the
 * human-readable message, so a code must never change meaning once released.
 */
public interface ErrorCode {

    /** Stable identifier, {@code DOMAIN.NAME}, upper case. */
    String code();

    /** HTTP status the error maps to at the edge of the service. */
    int httpStatus();

    /** Default message; safe to show to API clients (no internal details). */
    String defaultMessage();
}
