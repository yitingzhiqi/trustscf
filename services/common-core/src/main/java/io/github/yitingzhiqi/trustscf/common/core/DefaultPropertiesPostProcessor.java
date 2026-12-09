package io.github.yitingzhiqi.trustscf.common.core;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Properties;
import java.util.function.Predicate;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.PropertiesPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;

/**
 * Adds a common module's default properties with the lowest precedence, so a service's own
 * {@code application.yml}, environment variables and Nacos always win.
 */
public abstract class DefaultPropertiesPostProcessor implements EnvironmentPostProcessor {

    private final String name;
    private final String resource;

    protected DefaultPropertiesPostProcessor(String name, String resource) {
        this.name = name;
        this.resource = resource;
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Properties properties;
        try {
            properties = PropertiesLoaderUtils.loadProperties(new ClassPathResource(resource, getClass()));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + resource, e);
        }
        properties.keySet().removeIf(key -> skip(environment).test(key.toString()));
        environment.getPropertySources().addLast(new PropertiesPropertySource(name, properties));
    }

    /** Lets a subclass drop defaults that do not fit the current environment. */
    protected Predicate<String> skip(ConfigurableEnvironment environment) {
        return key -> false;
    }
}
