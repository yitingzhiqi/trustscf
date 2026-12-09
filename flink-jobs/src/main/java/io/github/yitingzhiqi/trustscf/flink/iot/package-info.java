/**
 * T104: per-shipment-batch Merkle roots over IoT telemetry, original batch files in S3 (SeaweedFS),
 * roots anchored through the ledger service, aggregates in ClickHouse, and an offline verifier.
 * Rules (leaf order, hash, odd levels, keys) are fixed in docs/iot/merkle-batches.md and ADR-0012.
 */
package io.github.yitingzhiqi.trustscf.flink.iot;
