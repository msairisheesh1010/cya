package com.cya.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/** The first-sync cap per hour: one default, overridden per rate-limit group (BambooHR: one company per subdomain). */
class AdmissionCapTest {

    @Test
    void theShippedConfigRaisesOnlyBambooHr() throws Exception {
        var env = new StandardEnvironment();
        new YamlPropertySourceLoader().load("app", new ClassPathResource("application.yml"))
                .forEach(env.getPropertySources()::addLast);
        var admission = Binder.get(env).bind("cya.discovery.admission", DiscoveryProperties.Admission.class).get();

        assertThat(admission.maxPerHour(".bamboohr.com")).isEqualTo(180);
        assertThat(admission.maxPerHour("api.smartrecruiters.com")).isEqualTo(60);
        assertThat(admission.maxPerHour(".myworkdayjobs.com")).isEqualTo(60);
    }

    @Test
    void withoutOverridesEveryGroupGetsTheDefault() {
        var admission = new DiscoveryProperties.Admission(0.8, 60, Duration.ofMinutes(1));
        assertThat(admission.maxPerHour(".bamboohr.com")).isEqualTo(60);
        assertThat(admission.maxPerHourByGroup()).isEmpty();
    }
}
