/**
 * Business events of scf-core (T111): Kafka topic names, the JSON payloads, and the rule that turns an
 * order event into a reconciliation document. scf-core publishes and anchors with these types; reconcile
 * consumes with them. Both sides use this module rather than a copy, so a document reconcile builds from an
 * event hashes exactly like the one scf-core anchored. No dependencies besides reconcile-api.
 */
package io.github.yitingzhiqi.trustscf.scf.events;
