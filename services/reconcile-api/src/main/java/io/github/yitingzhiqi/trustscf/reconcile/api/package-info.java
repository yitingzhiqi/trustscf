/**
 * Reconciliation contract (T107, ADR-0013): the four document types, their source parties, and the
 * canonical hashing rule. The data generator anchors with this rule and the reconcile service
 * verifies with it, so both sides must use this module rather than a copy. No third-party
 * dependencies besides ledger-api's value types.
 */
package io.github.yitingzhiqi.trustscf.reconcile.api;
