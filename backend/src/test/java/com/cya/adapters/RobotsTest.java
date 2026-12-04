package com.cya.adapters;

import com.cya.adapters.AdapterTestSupport.RoutedHttp;
import org.junit.jupiter.api.Test;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;

class RobotsTest {

    private static boolean allowed(String robots, String url) throws InterruptedException {
        return new Robots().allowed(new RoutedHttp().on("/robots.txt", 200, robots), URI.create(url));
    }

    @Test
    void successFactorsDisallowsSearchQueries() throws InterruptedException {
        String rmk = "User-Agent: *\nAllow: /\nDisallow: /*?q=\nDisallow: /*&q=\n";
        assertThat(allowed(rmk, "https://careers.example.com/search/?q=java")).isFalse();
        assertThat(allowed(rmk, "https://careers.example.com/search/?locationsearch=&q=")).isFalse();
        assertThat(allowed(rmk, "https://careers.example.com/sitemap.xml")).isTrue();
        assertThat(allowed(rmk, "https://careers.example.com/job/Austin-Engineer-TX-78701/123/")).isTrue();
    }

    @Test
    void longestRuleWinsAndAllowWinsTies() throws InterruptedException {
        String r = "User-agent: *\nDisallow: /jobs/\nAllow: /jobs/search\nDisallow: /jobs/*login\n";
        assertThat(allowed(r, "https://x.icims.com/jobs/search?ss=1")).isTrue();
        assertThat(allowed(r, "https://x.icims.com/jobs/123/login")).isFalse();
        assertThat(allowed(r, "https://x.icims.com/jobs/intro")).isFalse();
        assertThat(allowed(r, "https://x.icims.com/about")).isTrue();
    }

    @Test
    void ourOwnGroupReplacesTheStarGroup() throws InterruptedException {
        String r = "User-agent: *\nDisallow: /\n\nUser-agent: CyaJobTracker\nDisallow: /private\n";
        assertThat(allowed(r, "https://x.test/jobs")).isTrue();
        assertThat(allowed(r, "https://x.test/private/a")).isFalse();
    }

    @Test
    void dollarAnchorsTheEnd() throws InterruptedException {
        String r = "User-agent: *\nDisallow: /*.pdf$\n";
        assertThat(allowed(r, "https://x.test/a.pdf")).isFalse();
        assertThat(allowed(r, "https://x.test/a.pdf?x=1")).isTrue();
    }

    @Test
    void missingRobotsAllowsAndUnreachableDisallows() throws InterruptedException {
        assertThat(new Robots().allowed(new RoutedHttp(), URI.create("https://x.test/jobs"))).isTrue(); // 404
        assertThat(new Robots().allowed(new RoutedHttp().on("/robots.txt", 503, ""), URI.create("https://x.test/jobs")))
                .isFalse();
    }

    @Test
    void cachedPerHost() throws InterruptedException {
        var robots = new Robots();
        var http = new RoutedHttp().on("/robots.txt", 200, "User-agent: *\nDisallow: /x\n");
        robots.allowed(http, URI.create("https://a.test/1"));
        robots.allowed(http, URI.create("https://a.test/2"));
        robots.allowed(http, URI.create("https://b.test/1"));
        assertThat(http.count("GET", "/robots.txt")).isEqualTo(2);
    }
}
