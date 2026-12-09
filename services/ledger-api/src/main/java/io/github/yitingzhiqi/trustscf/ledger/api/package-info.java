/**
 * LedgerService contract (ADR-0002), moved unchanged from the T006 spike in T102. Business services
 * depend only on this module; they never see the chain SDK or the ledger service's internals.
 * No third-party dependencies on purpose.
 */
package io.github.yitingzhiqi.trustscf.ledger.api;
