package io.github.yitingzhiqi.trustscf.riskagent;

/**
 * For {@code @SpringBootTest}s that run under {@code make verify} (no containers): no DataSource, no Flyway.
 * Such a test replaces the MySQL proposal store with {@code InMemoryProposalStore} through {@code @TestBean};
 * {@code FinancingReviewIT} covers the real one on MySQL.
 */
public final class NoDatabase {

    public static final String EXCLUDE = "spring.autoconfigure.exclude="
            + "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
            + "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration,"
            + "org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration,"
            + "org.springframework.boot.jdbc.autoconfigure.JdbcClientAutoConfiguration,"
            + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration";

    private NoDatabase() {
    }
}
