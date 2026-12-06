package com.cya;

import com.cya.discovery.DiscoverCommand;
import com.cya.pipeline.ClassifyCommand;
import com.cya.polling.PollOnceCommand;
import com.cya.search.ReindexCommand;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Entry point. The first argument picks a mode:
 * <ul>
 *   <li>(none)  — API server; polls only if CYA_POLLING_ENABLED=true</li>
 *   <li>{@code run} — API server + continuous polling</li>
 *   <li>{@code poll-once [--dry-run] [--company=x] [--type=GREENHOUSE]} — poll every source once, print a
 *       summary and exit (no web server)</li>
 *   <li>{@code discover ...} — find Greenhouse/Lever/Ashby boards via Common Crawl (DiscoverCommand)</li>
 *   <li>{@code resolve ...} — fingerprint careers URLs of large employers, register, baseline-poll, report
 *       (ResolveCommand)</li>
 *   <li>{@code classify [--all] [--report]} — classify stored jobs, print the breakdown</li>
 *   <li>{@code reindex} — rebuild the Meilisearch index from Postgres (zero downtime swap)</li>
 * </ul>
 * CLI commands run without the web server, without @Scheduled jobs and without per-poll search flushes:
 * rows they change stay marked for the indexer, and the server catches up when it runs.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class CyaApplication {

    public static void main(String[] args) {
        String command = args.length > 0 && !args[0].startsWith("-") ? args[0] : "serve";
        List<String> springArgs = new ArrayList<>(Arrays.asList(args));
        var app = new SpringApplication(CyaApplication.class);
        // network-heavy commands hold NetworkLock for their whole run: one at a time
        String lock = lockName(command, args);
        if (lock != null) springArgs.add("--cya.lock.command=" + lock);

        switch (command) {
            case "serve" -> start(app, springArgs);
            case "run" -> {
                // Command-line properties have the highest precedence, so this wins over .env / environment.
                springArgs.add("--cya.polling.enabled=true");
                start(app, springArgs);
            }
            case "poll-once" -> cli(app, springArgs, args, List.of(),
                    ctx -> ctx.getBean(PollOnceCommand.class).run(args));
            case "discover" -> cli(app, springArgs, args, List.of(
                            "--logging.level.com.cya.discovery=INFO",          // progress lines
                            "--logging.level.com.cya.polling.PollWorker=WARN"), // thousands of sync polls
                    ctx -> ctx.getBean(DiscoverCommand.class).run(args));
            case "discover-enterprise" -> cli(app, springArgs, args, List.of(
                            "--logging.level.com.cya.discovery=INFO",
                            "--logging.level.com.cya.polling.BaselineAdmission=INFO",
                            "--logging.level.com.cya.polling.PollWorker=WARN"),
                    ctx -> ctx.getBean(com.cya.discovery.EnterpriseDiscoverCommand.class).run(args));
            case "resolve" -> cli(app, springArgs, args, List.of(
                            "--logging.level.com.cya.polling.PollWorker=WARN"),
                    ctx -> ctx.getBean(com.cya.discovery.ResolveCommand.class).run(args));
            case "classify" -> cli(app, springArgs, args, List.of(
                            "--logging.level.com.cya.pipeline.ClassifyCommand=INFO"),
                    ctx -> ctx.getBean(ClassifyCommand.class).run(args));
            case "vapid-keys" -> {
                // No Spring context: just a key pair to paste into .env.
                try {
                    String[] keys = com.cya.alerts.Vapid.generateKeys();
                    System.out.println("# Browser push (VAPID) keys: add these lines to .env, then restart ./cya run.");
                    System.out.println("# Keep the private key secret. Changing the keys means every browser must enable");
                    System.out.println("# notifications again.");
                    System.out.println("VAPID_PUBLIC_KEY=" + keys[0]);
                    System.out.println("VAPID_PRIVATE_KEY=" + keys[1]);
                    // .env is read as .properties: a '#' only starts a comment at the start of a line
                    System.out.println("# VAPID_SUBJECT: a contact for push service operators (mailto: or https:)");
                    System.out.println("VAPID_SUBJECT=mailto:you@example.com");
                } catch (java.security.GeneralSecurityException e) {
                    e.printStackTrace();
                    System.exit(1);
                }
            }
            case "reindex" -> cli(app, springArgs, args, List.of(
                            "--logging.level.com.cya.search=INFO"),
                    ctx -> ctx.getBean(ReindexCommand.class).run(args));
            default -> {
                System.err.println("Unknown command '" + command
                        + "'. Use: run | poll-once [--dry-run] | discover | discover-enterprise | resolve | classify | reindex"
                        + " | vapid-keys");
                System.exit(2);
            }
        }
    }

    private static void cli(SpringApplication app, List<String> springArgs, String[] args, List<String> extra,
                            Command command) {
        app.setWebApplicationType(WebApplicationType.NONE);
        springArgs.add("--cya.polling.enabled=false");
        springArgs.add("--cya.scheduling.enabled=false");
        springArgs.add("--cya.search.sync-enabled=false");
        springArgs.add("--spring.main.banner-mode=off");
        springArgs.add("--logging.level.root=WARN");
        springArgs.addAll(extra);
        var ctx = start(app, springArgs);
        int code;
        try {
            code = command.run(ctx);
        } catch (Exception e) {
            e.printStackTrace();
            code = 1;
        }
        final int exit = code;
        System.exit(SpringApplication.exit(ctx, () -> exit));
    }

    /** Read-only flags: these runs make no requests to job sites, so they don't take the lock. */
    private static final List<String> READ_ONLY_FLAGS = List.of("--report", "--rename-preview", "--retier");

    /**
     * The lock name of a network-heavy command, or null. The API-only server ("serve") takes the lock only if it
     * polls (decided by NetworkLock from cya.polling.enabled); classify and reindex make no requests to job sites.
     */
    static String lockName(String command, String[] args) {
        return switch (command) {
            case "run", "poll-once", "discover", "discover-enterprise", "resolve" ->
                    Arrays.stream(args).anyMatch(READ_ONLY_FLAGS::contains) ? null : command;
            default -> null;
        };
    }

    /** Starts the context; if another command holds the network lock, says which and exits with code 4. */
    private static ConfigurableApplicationContext start(SpringApplication app, List<String> springArgs) {
        try {
            return app.run(springArgs.toArray(String[]::new));
        } catch (RuntimeException e) {
            for (Throwable t = e; t != null; t = t.getCause()) {
                // NetworkLockFailureAnalyzer already printed which command holds the lock
                if (t instanceof NetworkLock.Held) System.exit(4);
            }
            throw e;
        }
    }

    @FunctionalInterface
    private interface Command {
        int run(ConfigurableApplicationContext ctx) throws Exception;
    }
}
