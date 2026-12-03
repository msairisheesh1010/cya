package com.cya.events;

import com.cya.search.JobDocuments;
import com.cya.search.JobSummary;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import java.util.List;

/** Turns the DB ids of newly inserted jobs into NewJobEvents, keeping only open IT jobs. */
@Component
public class NewJobPublisher {

    private static final Logger log = LoggerFactory.getLogger(NewJobPublisher.class);

    private final JobDocuments documents;
    private final ApplicationEventPublisher events;

    public NewJobPublisher(JobDocuments documents, ApplicationEventPublisher events) {
        this.documents = documents;
        this.events = events;
    }

    /** @return events published */
    public int publish(List<Long> newJobIds) {
        if (newJobIds.isEmpty()) return 0;
        int n = 0;
        for (var doc : documents.byIds(newJobIds)) {
            if (doc.closed()) continue;
            try {
                events.publishEvent(new NewJobEvent(JobSummary.from(doc)));
                n++;
            } catch (RuntimeException e) {
                // One failing listener must not stop the others' events or fail the poll.
                log.warn("new-job listener failed jobId={} error={}", doc.id(), e.toString());
            }
        }
        return n;
    }
}
