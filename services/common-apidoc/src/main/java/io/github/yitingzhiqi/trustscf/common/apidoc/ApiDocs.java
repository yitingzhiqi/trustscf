package io.github.yitingzhiqi.trustscf.common.apidoc;

import static org.assertj.core.api.Assertions.assertThat;

import io.swagger.v3.oas.models.OpenAPI;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;
import org.mockito.Mockito;
import org.springdoc.core.configuration.SpringDocConfiguration;
import org.springdoc.core.customizers.GlobalOpenApiCustomizer;
import org.springdoc.core.properties.SpringDocConfigProperties;
import org.springdoc.core.utils.SpringDocUtils;
import org.springdoc.webmvc.core.configuration.SpringDocWebMvcConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.util.ClassUtils;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Keeps {@code docs/api/<service>.json} equal to what the service's controllers declare (T613, ADR-0037).
 *
 * <p>Every {@code @RestController} under the service's package is put, as a mock, into a small web context with
 * springdoc. Only the request mappings, types and annotations are read, so no database, broker or model is
 * needed and the document cannot leave out a new controller. The running services do not contain springdoc.
 *
 * <pre>
 * ApiDocs.forService("scf-core", ScfCoreApplication.class).title("...").description("...").verify();
 * </pre>
 *
 * {@link #verify()} fails when the committed file differs; {@code make api-docs} rewrites it.
 */
public final class ApiDocs {

    /** {@code -Dapidoc.update=true} (make api-docs) writes the file instead of comparing it. */
    static final String UPDATE = "apidoc.update";

    private static final JsonMapper JSON = JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build();

    private final String service;
    private final Class<?> application;
    private final List<String> hiddenPaths = new ArrayList<>();
    private String title;
    private String description = "";
    private ApiStyle style = ApiStyle.PUBLIC;

    private ApiDocs(String service, Class<?> application) {
        this.service = service;
        this.application = application;
        this.title = service;
    }

    /** @param application any class in the service's root package */
    public static ApiDocs forService(String service, Class<?> application) {
        return new ApiDocs(service, application);
    }

    public ApiDocs title(String value) {
        this.title = value;
        return this;
    }

    public ApiDocs description(String value) {
        this.description = value;
        return this;
    }

    /** How callers authenticate and what errors look like; {@link ApiStyle#PUBLIC} unless set. */
    public ApiDocs style(ApiStyle value) {
        this.style = value;
        return this;
    }

    /** Ant patterns of endpoints that outside callers cannot reach. */
    public ApiDocs hide(String... antPatterns) {
        hiddenPaths.addAll(List.of(antPatterns));
        return this;
    }

    /** Controller argument types filled in by the service itself, not sent by the client. */
    public ApiDocs resolvedArgument(Class<?> type) {
        SpringDocUtils.getConfig().addRequestWrapperToIgnore(type);
        return this;
    }

    /** Fails when {@code docs/api/<service>.json} is missing or differs from the controllers. */
    public void verify() {
        verify(docsDirectory().resolve(service + ".json"), Boolean.getBoolean(UPDATE));
    }

    void verify(Path file, boolean update) {
        String generated = generate();
        try {
            if (update) {
                Files.writeString(file, generated);
                return;
            }
            assertThat(file).as("OpenAPI document of %s; run `make api-docs` and commit it", service).exists();
            assertThat(Files.readString(file))
                    .as("%s no longer matches the controllers; run `make api-docs` and commit the result", file)
                    .isEqualTo(generated);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The document as committed: indented, with paths and schemas in a fixed order. */
    String generate() {
        var generated = new AtomicReference<String>();
        var runner = new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class,
                        HttpMessageConvertersAutoConfiguration.class, DispatcherServletAutoConfiguration.class,
                        WebMvcAutoConfiguration.class, SpringDocConfiguration.class, SpringDocConfigProperties.class,
                        SpringDocWebMvcConfiguration.class))
                .withPropertyValues("springdoc.paths-to-exclude=" + String.join(",", hiddenPaths),
                        "springdoc.default-produces-media-type=application/json")
                .withBean(OpenAPI.class, () -> style.document(title, description))
                .withBean(GlobalOpenApiCustomizer.class, () -> style::complete);
        for (Class<?> controller : controllers()) {
            runner = withMock(runner, controller);
        }
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            var response = MockMvcBuilders.webAppContextSetup(context).build()
                    .perform(MockMvcRequestBuilders.get("/v3/api-docs")).andReturn().getResponse();
            assertThat(response.getStatus()).isEqualTo(HttpStatus.OK.value());
            generated.set(format(response.getContentAsString(StandardCharsets.UTF_8)));
        });
        return generated.get();
    }

    private static <T> WebApplicationContextRunner withMock(WebApplicationContextRunner runner, Class<T> type) {
        return runner.withBean(type, () -> Mockito.mock(type));
    }

    private List<Class<?>> controllers() {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        List<Class<?>> found = new ArrayList<>();
        scanner.findCandidateComponents(application.getPackageName()).stream()
                .map(candidate -> candidate.getBeanClassName()).sorted()
                .forEach(name -> found.add(ClassUtils.resolveClassName(name, application.getClassLoader())));
        assertThat(found).as("controllers under %s", application.getPackageName()).isNotEmpty();
        return found;
    }

    /** Paths and schemas sorted by name; record components keep their declared order. */
    private static String format(String document) {
        var root = (ObjectNode) JSON.readTree(document);
        sort(root, "paths");
        if (root.get("components") instanceof ObjectNode components) {
            sort(components, "schemas");
        }
        return JSON.writeValueAsString(root).replace("\r\n", "\n") + "\n";
    }

    private static void sort(ObjectNode parent, String field) {
        if (parent.get(field) instanceof ObjectNode object) {
            var sorted = new TreeMap<String, JsonNode>();
            object.properties().forEach(entry -> sorted.put(entry.getKey(), entry.getValue()));
            object.removeAll();
            object.setAll(sorted);
        }
    }

    /** Maven runs tests in the module directory, an IDE maybe in the repository root. */
    private static Path docsDirectory() {
        for (Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            Path candidate = dir.resolve("docs/api");
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("docs/api not found above " + Path.of("").toAbsolutePath());
    }
}
