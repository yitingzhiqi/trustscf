package io.github.yitingzhiqi.trustscf.flink.iot;

/**
 * What happened to one batch window: the aggregates plus where its file and its root went. One row of
 * ClickHouse table {@code iot_batch_anchor}.
 *
 * @param anchorStatus {@code SUCCEEDED}, {@code PENDING}, {@code DEAD}, {@code CONFLICT}, {@code REJECTED}
 *                     (see {@link LedgerClient.AnchorOutcome}) or {@code OBJECT_CONFLICT} when a different
 *                     file already sits under the object key (nothing anchored, nothing overwritten)
 */
public record BatchAnchorResult(
        MerkleBatch batch,
        String anchorKey,
        String objectKey,
        String anchorStatus,
        Long ledgerMessageId,
        String txHash,
        String errorCode) {

    public static final String OBJECT_CONFLICT = "OBJECT_CONFLICT";
}
