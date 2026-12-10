package io.github.yitingzhiqi.trustscf.docdatagen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class DocDatagenTest {

    @TempDir
    Path dir;

    @Test
    void writesEveryVersionAndAManifestOfItsFacts() throws Exception {
        var config = DatagenConfig.parse(new String[] {"--contracts", "1", "--policies", "1", "--revise", "2",
                "--out", dir.toString()});
        var out = new ByteArrayOutputStream();

        var docs = DocDatagen.run(config, null, new PrintStream(out, true, StandardCharsets.UTF_8));

        assertThat(docs).hasSize(6 + 2);
        assertThat(dir.resolve("contract-purchase-0001.v1.md")).exists();
        assertThat(dir.resolve("contract-purchase-0001.v2.md")).exists();
        assertThat(dir.resolve("contract-factoring-0001.v2.md")).exists();
        JsonNode manifest = JsonMapper.builder().build().readTree(Files.readString(dir.resolve("manifest.json")));
        assertThat(manifest.path("documents")).hasSize(8);
        JsonNode first = manifest.path("documents").get(0);
        assertThat(first.path("facts").get(0).path("key").isString()).isTrue();
        assertThat(first.has("anchorKey")).as("nothing imported").isFalse();
    }

    @Test
    void rejectsImpossibleOptions() {
        assertThatThrownBy(() -> DatagenConfig.parse(new String[] {"--contracts", "0", "--policies", "0"}))
                .hasMessageContaining("nothing to generate");
        assertThatThrownBy(() -> DatagenConfig.parse(new String[] {"--contracts", "1", "--revise", "4"}))
                .hasMessageContaining("--revise");
        assertThatThrownBy(() -> DatagenConfig.parse(new String[] {"--seed", "x"})).hasMessageContaining("--seed");
        assertThatThrownBy(() -> DatagenConfig.parse(new String[] {"--bogus", "1"})).hasMessageContaining("Unknown");
    }
}
