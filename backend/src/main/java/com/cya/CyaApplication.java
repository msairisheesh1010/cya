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

        switch (command) {
            case "serve" -> app.run(args);
            case "run" -> {
                // Command-line properties have the highest precedence, so this wins over .env / environment.
                springArgs.add("--cya.polling.enabled=true");
                app.run(springArgs.toArray(String[]::new));
            }
            case "poll-once" -> cli(app, springArgs, args, List.of(),
                    ctx -> ctx.getBean(PollOnceCommand.class).run(args));
            case "discover" -> cli(app, springArgs, args, List.of(
                            "--logging.level.com.cya.discovery=INFO",          // progress lines
                            "--logging.level.com.cya.polling.PollWorker=WARN"), // thousands of sync polls
                    ctx -> ctx.getBean(DiscoverCommand.class).run(args));
            case "resolve" -> cli(app, springArgs, args, List.of(
                            "--logging.level.com.cya.polling.PollWorker=WARN"),
                    ctx -> ctx.getBean(com.cya.discovery.ResolveCommand.class).run(args));
            case "classify" -> cli(app, springArgs, args, List.of(
                            "--logging.level.com.cya.pipeline.ClassifyCommand=INFO"),
                    ctx -> ctx.getBean(ClassifyCommand.class).run(args));
            case "reindex" -> cli(app, springArgs, args, List.of(
                            "--logging.level.com.cya.search=INFO"),
                    ctx -> ctx.getBean(ReindexCommand.class).run(args));
            default -> {
                System.err.println("Unknown command '" + command
                        + "'. Use: run | poll-once [--dry-run] | discover | resolve | classify | reindex");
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
        var ctx = app.run(springArgs.toArray(String[]::new));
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

    @FunctionalInterface
    private interface Command {
        int run(ConfigurableApplicationContext ctx) throws Exception;
    }
}
