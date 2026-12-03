package com.cya;

import com.cya.discovery.DiscoverCommand;
import com.cya.polling.PollOnceCommand;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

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
 * </ul>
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
            case "poll-once" -> {
                app.setWebApplicationType(WebApplicationType.NONE);
                springArgs.add("--cya.polling.enabled=false");
                springArgs.add("--spring.main.banner-mode=off");
                springArgs.add("--logging.level.root=WARN");
                var ctx = app.run(springArgs.toArray(String[]::new));
                int code = ctx.getBean(PollOnceCommand.class).run(args);
                System.exit(SpringApplication.exit(ctx, () -> code));
            }
            case "discover" -> {
                app.setWebApplicationType(WebApplicationType.NONE);
                springArgs.add("--cya.polling.enabled=false");
                springArgs.add("--spring.main.banner-mode=off");
                springArgs.add("--logging.level.root=WARN");
                springArgs.add("--logging.level.com.cya.discovery=INFO");   // progress lines
                springArgs.add("--logging.level.com.cya.polling.PollWorker=WARN"); // thousands of sync polls
                var ctx = app.run(springArgs.toArray(String[]::new));
                int code;
                try {
                    code = ctx.getBean(DiscoverCommand.class).run(args);
                } catch (Exception e) {
                    e.printStackTrace();
                    code = 1;
                }
                final int exit = code;
                System.exit(SpringApplication.exit(ctx, () -> exit));
            }
            default -> {
                System.err.println("Unknown command '" + command + "'. Use: run | poll-once [--dry-run] | discover");
                System.exit(2);
            }
        }
    }
}
