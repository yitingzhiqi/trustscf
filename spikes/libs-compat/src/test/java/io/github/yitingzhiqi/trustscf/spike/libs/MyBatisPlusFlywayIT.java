package io.github.yitingzhiqi.trustscf.spike.libs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.spike.libs.receivable.Receivable;
import io.github.yitingzhiqi.trustscf.spike.libs.receivable.ReceivableMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest
@Import(TestContainersConfig.class)
class MyBatisPlusFlywayIT {

    @Autowired
    ReceivableMapper mapper;

    @Autowired
    JdbcTemplate jdbc;

    private static String uniqueNo() {
        return "AR-" + UUID.randomUUID();
    }

    @Test
    void flywayAppliedTheMigrationOnMySql8() {
        Integer applied = jdbc.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '1' AND success = 1", Integer.class);
        String serverVersion = jdbc.queryForObject("SELECT VERSION()", String.class);

        assertThat(applied).isEqualTo(1);
        assertThat(serverVersion).startsWith("8.");
    }

    @Test
    void insertsAndReadsBackWithGeneratedIdAndDefaults() {
        var receivable = Receivable.of(uniqueNo(), new BigDecimal("12345.67"));

        assertThat(mapper.insert(receivable)).isEqualTo(1);
        var loaded = mapper.selectById(receivable.getId());

        assertThat(receivable.getId()).isNotNull();
        assertThat(loaded.getAmount()).isEqualByComparingTo("12345.67");
        assertThat(loaded.getVersion()).isZero();
        assertThat(loaded.getCreatedAt()).isNotNull();
    }

    @Test
    void duplicateBusinessKeyIsRejectedByUniqueIndex() {
        var no = uniqueNo();
        mapper.insert(Receivable.of(no, BigDecimal.TEN));

        assertThatThrownBy(() -> mapper.insert(Receivable.of(no, BigDecimal.ONE)))
                .isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void optimisticLockRejectsStaleUpdate() {
        var receivable = Receivable.of(uniqueNo(), new BigDecimal("100.00"));
        mapper.insert(receivable);
        var first = mapper.selectById(receivable.getId());
        var stale = mapper.selectById(receivable.getId());

        first.setStatus("CONFIRMED");
        stale.setStatus("FINANCED");

        assertThat(mapper.updateById(first)).isEqualTo(1);
        assertThat(mapper.updateById(stale)).as("stale version must not overwrite").isZero();
        var current = mapper.selectById(receivable.getId());
        assertThat(current.getStatus()).isEqualTo("CONFIRMED");
        assertThat(current.getVersion()).isEqualTo(1);
    }

    @Test
    void paginationInterceptorCountsAndLimits() {
        var prefix = "PG-" + UUID.randomUUID() + "-";
        for (int i = 0; i < 5; i++) {
            mapper.insert(Receivable.of(prefix + i, BigDecimal.valueOf(i)));
        }

        var page = mapper.selectPage(new Page<Receivable>(2, 2),
                Wrappers.<Receivable>lambdaQuery()
                        .likeRight(Receivable::getReceivableNo, prefix)
                        .orderByAsc(Receivable::getReceivableNo));

        assertThat(page.getTotal()).isEqualTo(5);
        assertThat(page.getPages()).isEqualTo(3);
        assertThat(page.getRecords()).extracting(Receivable::getReceivableNo)
                .containsExactly(prefix + 2, prefix + 3);
    }

    @Test
    void logicalDeleteHidesRowButKeepsIt() {
        var receivable = Receivable.of(uniqueNo(), BigDecimal.ONE);
        mapper.insert(receivable);

        assertThat(mapper.deleteById(receivable.getId())).isEqualTo(1);

        assertThat(mapper.selectById(receivable.getId())).isNull();
        Integer physicallyPresent = jdbc.queryForObject(
                "SELECT COUNT(*) FROM receivable WHERE id = ? AND deleted = 1", Integer.class, receivable.getId());
        assertThat(physicallyPresent).isEqualTo(1);
    }
}
