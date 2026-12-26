package com.tomato.live.configuration;

import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.util.Assert;

@Configuration(proxyBeanMethods = false)
@Profile("production")
class ProductionConfiguration {
    ProductionConfiguration(Environment environment) {
        for (String variable : new String[] {"DB_URL", "DB_USER", "DB_PASSWORD"}) {
            Assert.hasText(environment.getProperty(variable), variable + " is required in production");
        }
    }
}
