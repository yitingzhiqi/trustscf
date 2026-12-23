package io.github.yitingzhiqi.trustscf.common.ai;

import io.github.yitingzhiqi.trustscf.common.core.DefaultPropertiesPostProcessor;

/** Logging conventions shared by every service that calls a model. */
public class AiDefaultsPostProcessor extends DefaultPropertiesPostProcessor {

    public AiDefaultsPostProcessor() {
        super("trustscfCommonAiDefaults", "/META-INF/trustscf/ai-defaults.properties");
    }
}
