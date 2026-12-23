package io.github.yitingzhiqi.trustscf.riskagent.audit;

import java.util.List;
import java.util.Optional;

/** Reports are only ever added. */
public interface AuditReportStore {

    /** @return the id of the stored report */
    long save(AuditReport report);

    /** Newest first, without findings; {@code beforeId} is exclusive. */
    List<AuditReport> list(long beforeId, int limit);

    /** With findings. */
    Optional<AuditReport> find(long id);
}
