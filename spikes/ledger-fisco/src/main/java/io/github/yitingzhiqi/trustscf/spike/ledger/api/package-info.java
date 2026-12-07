/**
 * LedgerService contract draft (ADR-0002). Business services depend only on this package;
 * they never see the chain SDK. This package has no third-party dependencies on purpose,
 * so that it can later move into a shared API module unchanged.
 */
package io.github.yitingzhiqi.trustscf.spike.ledger.api;
