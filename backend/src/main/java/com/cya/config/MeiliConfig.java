package com.cya.config;

import com.meilisearch.sdk.Client;
import com.meilisearch.sdk.Config;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class MeiliConfig {

    @Bean
    public Client meiliClient(CyaProperties props) {
        return new Client(new Config(props.meili().url(), props.meili().masterKey()));
    }
}
