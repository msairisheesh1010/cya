package com.cya.events;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Open {@code /api/stream} connections. Each NewJobEvent goes to every client as an SSE {@code new-job} event
 * (data = JobSummary JSON, id = job id). A heartbeat comment every 25 s keeps proxies from closing idle
 * connections and lets us notice dead clients. The heartbeat has its own one-thread scheduler, so it runs in
 * every mode (Spring's @Scheduled only runs while polling).
 * Connections expire after 30 minutes; EventSource reconnects on its own.
 */
@Component
public class SseHub {

    private static final Logger log = LoggerFactory.getLogger(SseHub.class);
    static final Duration HEARTBEAT = Duration.ofSeconds(25);
    static final Duration CONNECTION_TTL = Duration.ofMinutes(30);

    private final Set<SseEmitter> clients = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sse-heartbeat");
        t.setDaemon(true);
        return t;
    });

    public SseHub() {
        heartbeat.scheduleAtFixedRate(this::sendHeartbeat, HEARTBEAT.toSeconds(), HEARTBEAT.toSeconds(),
                TimeUnit.SECONDS);
    }

    public SseEmitter subscribe() {
        SseEmitter emitter = new SseEmitter(CONNECTION_TTL.toMillis());
        clients.add(emitter);
        emitter.onCompletion(() -> clients.remove(emitter));
        emitter.onTimeout(() -> clients.remove(emitter));
        emitter.onError(e -> clients.remove(emitter));
        // First bytes right away, so the client (and any proxy) sees an open stream.
        send(emitter, SseEmitter.event().comment("connected").reconnectTime(3000));
        return emitter;
    }

    public int clientCount() {
        return clients.size();
    }

    @EventListener
    public void onNewJob(NewJobEvent e) {
        // A builder accumulates state when built, so each client gets a fresh one.
        for (SseEmitter c : clients) {
            send(c, SseEmitter.event().name("new-job").id(Long.toString(e.job().id()))
                    .data(e.job(), MediaType.APPLICATION_JSON));
        }
    }

    void sendHeartbeat() {
        for (SseEmitter c : clients) send(c, SseEmitter.event().comment("heartbeat"));
    }

    private void send(SseEmitter c, SseEmitter.SseEventBuilder event) {
        try {
            c.send(event);
        } catch (IOException | IllegalStateException e) {
            // Client went away (or the emitter already completed): drop it.
            clients.remove(c);
            log.debug("sse client dropped error={}", e.toString());
        }
    }

    @PreDestroy
    void shutdown() {
        heartbeat.shutdownNow();
        clients.forEach(SseEmitter::complete);
    }
}
