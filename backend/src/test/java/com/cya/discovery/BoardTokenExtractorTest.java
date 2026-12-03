package com.cya.discovery;

import com.cya.adapters.SourceType;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static com.cya.adapters.SourceType.ASHBY;
import static com.cya.adapters.SourceType.GREENHOUSE;
import static com.cya.adapters.SourceType.LEVER;
import static org.assertj.core.api.Assertions.assertThat;

class BoardTokenExtractorTest {

    @ParameterizedTest
    @CsvSource({
            "GREENHOUSE, https://boards.greenhouse.io/stripe,                              stripe",
            "GREENHOUSE, https://boards.greenhouse.io/stripe/jobs/8172510,                 stripe",
            "GREENHOUSE, https://job-boards.greenhouse.io/Carta/jobs/123?gh_src=x,         carta",
            "GREENHOUSE, https://boards.greenhouse.io/embed/job_board?for=acme,            acme",
            "GREENHOUSE, https://boards.greenhouse.io/embed/job_app?token=1&for=Acme-Co,   acme-co",
            "LEVER,      https://jobs.lever.co/palantir/6ed76ce8-4156-4b60-b120-403538bd66cd/apply, palantir",
            "LEVER,      http://jobs.lever.co/lemon.markets,                               lemon.markets",
            "ASHBY,      https://jobs.ashbyhq.com/ramp/34413f8d-26bf-4bbc-8ade-eb309a0e2245, ramp",
            "ASHBY,      https://jobs.ashbyhq.com/Notion,                                  notion",
            "ASHBY,      https://jobs.ashbyhq.com/open_ai/,                                open_ai",
    })
    void extractsToken(SourceType type, String url, String token) {
        assertThat(BoardTokenExtractor.extract(type, url)).contains(token);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "https://boards.greenhouse.io/",
            "https://boards.greenhouse.io/robots.txt",
            "https://boards.greenhouse.io/favicon.ico",
            "https://boards.greenhouse.io/embed/job_board",
            "https://boards.greenhouse.io/embed/job_board/js?for=",
            "https://jobs.lever.co/_next/static/chunk.js",
            "https://jobs.ashbyhq.com/api/non-user-graphql",
            "https://boards.greenhouse.io/%E2%80%8Bacme",
            "https://boards.greenhouse.io/acme%20corp",
            "https://boards.greenhouse.io/-leading-dash",
            "not a url at all ::",
    })
    void rejectsNonBoards(String url) {
        assertThat(BoardTokenExtractor.extract(GREENHOUSE, url)).isEmpty();
        assertThat(BoardTokenExtractor.extract(LEVER, url)).isEmpty();
        assertThat(BoardTokenExtractor.extract(ASHBY, url)).isEmpty();
    }
}
