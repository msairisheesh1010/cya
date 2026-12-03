package com.cya.api;

import com.cya.events.NewJobEvent;
import com.cya.search.JobSummary;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Development helpers, only when {@code cya.dev.enabled=true}: emit a fake new-job event to test the live feed
 * (and later alerts) without waiting for a real posting. Nothing is written to the database or the index.
 */
@RestController
@RequestMapping("/api/dev")
@ConditionalOnProperty(name = "cya.dev.enabled", havingValue = "true")
public class DevController {

    private final ApplicationEventPublisher events;
    private final AtomicLong ids = new AtomicLong(-1);

    public DevController(ApplicationEventPublisher events) {
        this.events = events;
    }

    @PostMapping("/emit-test-job")
    public JobSummary emitTestJob() {
        Instant now = Instant.now();
        var job = new JobSummary(ids.getAndDecrement(), "Senior Backend Engineer (test event)", "Cya Test Co",
                "example.com", "https://example.com/jobs/test", "Remote - US", null, null, "REMOTE",
                "Software Engineering", "Backend", "SENIOR", "FULL_TIME", "NOT_MENTIONED", "REMOTE_UNSPECIFIED",
                List.of("Java", "PostgreSQL", "Kubernetes"),
                new JobSummary.Salary(new java.math.BigDecimal("150000"), new java.math.BigDecimal("190000"), "USD",
                        "YEAR", new java.math.BigDecimal("150000"), new java.math.BigDecimal("190000")),
                now, now, now, false, false, null);
        events.publishEvent(new NewJobEvent(job));
        return job;
    }
}
