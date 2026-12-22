package io.github.yitingzhiqi.trustscf.riskagent;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.yitingzhiqi.trustscf.riskagent.audit.AuditReportStore;
import io.github.yitingzhiqi.trustscf.riskagent.audit.AuditRun;
import io.github.yitingzhiqi.trustscf.riskagent.audit.RunAuditStore;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.test.context.bean.override.convention.TestBean;

/** In-memory audit responses for HTTP/model tests. SQL behavior is exercised by the MySQL integration tests. */
public abstract class NoDatabase {

    public static final String EXCLUDE = "spring.autoconfigure.exclude="
            + "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
            + "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration,"
            + "org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration,"
            + "org.springframework.boot.jdbc.autoconfigure.JdbcClientAutoConfiguration,"
            + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration";

    @TestBean
    RunAuditStore audit;

    @TestBean
    AuditReportStore auditReports;

    protected static AuditReportStore auditReports() {
        return mock(AuditReportStore.class);
    }

    protected static RunAuditStore audit() {
        RunAuditStore fake = mock(RunAuditStore.class);
        Map<String, AuditRun> completed = new ConcurrentHashMap<>();
        when(fake.complete(any())).thenAnswer(call -> {
            AuditRun run = call.getArgument(0);
            completed.put(run.runId(), run);
            return true;
        });
        when(fake.findOwned(anyString(), anyString())).thenAnswer(call -> Optional
                .ofNullable(completed.get(call.<String>getArgument(0)))
                .filter(run -> run.requestedBy().equals(call.<String>getArgument(1))));
        when(fake.fail(any(), anyString(), any())).thenReturn(true);
        return fake;
    }
}
