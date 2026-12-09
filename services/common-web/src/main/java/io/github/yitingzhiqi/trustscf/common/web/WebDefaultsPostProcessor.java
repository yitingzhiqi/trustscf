package io.github.yitingzhiqi.trustscf.common.web;

import io.github.yitingzhiqi.trustscf.common.core.DefaultPropertiesPostProcessor;

/** Actuator and error-handling conventions shared by every servlet service. */
public class WebDefaultsPostProcessor extends DefaultPropertiesPostProcessor {

    public WebDefaultsPostProcessor() {
        super("trustscfCommonWebDefaults", "/META-INF/trustscf/web-defaults.properties");
    }
}
