package io.github.yitingzhiqi.trustscf.llmgateway;

import java.util.Locale;
import java.util.Set;

record ModelTarget(String provider, String model) {

    private static final Set<String> PROVIDERS = Set.of("qwen", "deepseek", "openai");

    static ModelTarget parse(String name) {
        if (name == null) {
            return null;
        }
        int separator = name.indexOf('/');
        if (separator <= 0 || name.substring(separator + 1).isBlank()
                || name.chars().anyMatch(Character::isISOControl)) {
            return null;
        }
        return new ModelTarget(name.substring(0, separator).toLowerCase(Locale.ROOT), name.substring(separator + 1));
    }

    boolean supported() {
        return PROVIDERS.contains(provider);
    }

    String qualifiedName() {
        return provider + "/" + model;
    }
}
