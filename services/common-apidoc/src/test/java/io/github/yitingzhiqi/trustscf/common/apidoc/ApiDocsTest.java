package io.github.yitingzhiqi.trustscf.common.apidoc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.common.apidoc.sample.SampleController;
import io.github.yitingzhiqi.trustscf.common.apidoc.undocumented.UndocumentedController;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ApiDocsTest {

    @TempDir
    Path dir;

    private static ApiDocs sample() {
        return ApiDocs.forService("sample", SampleController.class).title("Sample").hide("/api/sample/internal/**");
    }

    private static JsonNode document(ApiDocs docs) {
        return JsonMapper.shared().readTree(docs.generate());
    }

    @Test
    void addsWhatEveryPublicEndpointShares() {
        JsonNode operation = document(sample()).at("/paths/~1api~1sample~1{id}/post");

        assertThat(operation.at("/operationId").asString()).isEqualTo("updateSample");
        // X-Caller-Id comes from gateway-edge, so clients see the idempotency key and the path id only.
        assertThat(operation.at("/parameters").findValuesAsString("name")).containsExactly("Idempotency-Key", "id");
        assertThat(operation.at("/parameters/0/required").asBoolean()).isTrue();
        assertThat(operation.at("/responses/404/content/application~1problem+json/schema/$ref").asString())
                .isEqualTo("#/components/schemas/Problem");
        assertThat(operation.at("/responses/default").isMissingNode()).isFalse();
        assertThat(operation.at("/responses/200/content/application~1json/schema/$ref").asString())
                .isEqualTo("#/components/schemas/View");
    }

    @Test
    void leavesOutHiddenPaths() {
        assertThat(document(sample()).at("/paths").propertyNames()).containsExactly("/api/sample/{id}");
    }

    @Test
    void failsWhenTheCommittedFileIsMissingOrOutdated() throws IOException {
        Path file = dir.resolve("sample.json");
        assertThatThrownBy(() -> sample().verify(file, false)).isInstanceOf(AssertionError.class)
                .hasMessageContaining("make api-docs");

        sample().verify(file, true);
        sample().verify(file, false);

        Files.writeString(file, Files.readString(file).replace("Update a sample", "Old text"));
        assertThatThrownBy(() -> sample().verify(file, false)).isInstanceOf(AssertionError.class)
                .hasMessageContaining("make api-docs");
    }

    @Test
    void rejectsAnEndpointWithoutSummary() {
        assertThatThrownBy(() -> ApiDocs.forService("undocumented", UndocumentedController.class).generate())
                .hasStackTraceContaining("GET /api/undocumented needs @Operation(summary = ...)");
    }
}
