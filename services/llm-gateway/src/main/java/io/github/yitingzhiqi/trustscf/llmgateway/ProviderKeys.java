package io.github.yitingzhiqi.trustscf.llmgateway;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The vendor key for the next upstream attempt. With a key directory configured, each attempt reads the vendor's
 * file again, so replacing the file rotates the key without a restart (ADR-0043). A model call takes far longer
 * than reading one small local file, so there is no timer and no window in which the file and the key in use differ.
 */
final class ProviderKeys {

    /** Same names as the environment variables, so one Kubernetes Secret serves both. */
    static final Map<String, String> FILE_NAMES = Map.of(
            ModelTarget.QWEN, "TRUSTSCF_DASHSCOPE_API_KEY",
            ModelTarget.DEEPSEEK, "TRUSTSCF_DEEPSEEK_API_KEY",
            ModelTarget.OPENAI, "TRUSTSCF_OPENAI_API_KEY");

    private static final Logger log = LoggerFactory.getLogger(ProviderKeys.class);
    private static final int MAX_LENGTH = 4096;
    /** Anything else would be rejected by the HTTP client with a message that quotes the whole header. */
    private static final Pattern VALID = Pattern.compile("[\\x21-\\x7e]+");

    private final Map<String, Source> sources;

    ProviderKeys(GatewayProperties properties) {
        Path directory = properties.keyDirectory();
        if (directory != null && !Files.isDirectory(directory)) {
            throw new IllegalArgumentException("trustscf.llm-gateway.key-directory is not a directory: " + directory);
        }
        this.sources = Map.of(
                ModelTarget.QWEN, source(ModelTarget.QWEN, properties.qwen(), directory),
                ModelTarget.DEEPSEEK, source(ModelTarget.DEEPSEEK, properties.deepseek(), directory),
                ModelTarget.OPENAI, source(ModelTarget.OPENAI, properties.openai(), directory));
    }

    private static Source source(String provider, GatewayProperties.Provider settings, Path directory) {
        return new Source(provider, settings == null ? null : settings.apiKey(),
                directory == null ? null : directory.resolve(FILE_NAMES.get(provider)));
    }

    /** The key to send, or null or blank when none is configured. */
    String current(String provider) {
        return sources.get(provider).current();
    }

    private static final class Source {
        private final String provider;
        private final Path file;
        private String key;
        private boolean fromFile;
        private String problem;

        Source(String provider, String environmentKey, Path file) {
            this.provider = provider;
            this.key = environmentKey;
            this.file = file;
            if (file != null) {
                current();
                if (problem != null) {
                    // Starting on the environment key instead would hide that rotation is broken.
                    throw new IllegalArgumentException("Provider key file is " + problem + ": " + file);
                }
            }
        }

        synchronized String current() {
            if (file == null) {
                return key;
            }
            String found;
            String rejected;
            try (var input = Files.newInputStream(file)) {
                byte[] bytes = input.readNBytes(MAX_LENGTH + 1);
                found = new String(bytes, StandardCharsets.ISO_8859_1).strip();
                rejected = found.isEmpty() ? "empty"
                        : bytes.length > MAX_LENGTH || !VALID.matcher(found).matches() ? "malformed" : null;
            } catch (NoSuchFileException error) {
                found = null;
                rejected = "missing";
            } catch (IOException error) {
                found = null;
                rejected = "unreadable";
            }
            if (!fromFile && ("missing".equals(rejected) || "empty".equals(rejected))) {
                // This vendor has no key file (yet): the environment variable applies.
                return key;
            }
            if (rejected != null) {
                if (!rejected.equals(problem)) {
                    log.atWarn().addKeyValue("event", "provider_key_ignored").addKeyValue("provider", provider)
                            .addKeyValue("reason", rejected).log("Provider key file ignored, keeping the current key");
                }
                problem = rejected;
                return key;
            }
            problem = null;
            if (!fromFile || !found.equals(key)) {
                key = found;
                fromFile = true;
                log.atInfo().addKeyValue("event", "provider_key_loaded").addKeyValue("provider", provider)
                        .addKeyValue("fingerprint", fingerprint(found)).log("Provider key loaded from file");
            }
            return key;
        }
    }

    /** First 8 hex digits of the SHA-256: enough to tell two keys apart, useless for calling the vendor. */
    static String fingerprint(String key) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 4);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }
}
