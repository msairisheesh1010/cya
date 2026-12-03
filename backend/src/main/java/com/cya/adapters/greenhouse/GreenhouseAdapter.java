package com.cya.adapters.greenhouse;

import com.cya.adapters.FetchContext;
import com.cya.adapters.FetchResult;
import com.cya.adapters.HttpResponses;
import com.cya.adapters.JobSourceAdapter;
import com.cya.adapters.RawJob;
import com.cya.adapters.SourceType;
import com.cya.registry.CompanySource;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jsoup.parser.Parser;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import static com.cya.adapters.JsonNodes.isoInstant;
import static com.cya.adapters.JsonNodes.requiredConfig;
import static com.cya.adapters.JsonNodes.text;
import static com.cya.adapters.JsonNodes.texts;

/**
 * Greenhouse Job Board API: {@code GET boards-api.greenhouse.io/v1/boards/{token}/jobs?content=true}.
 * One response holds the whole board; supports ETag/304. Config: {@code {"boardToken": "stripe"}}.
 */
@Component
public class GreenhouseAdapter implements JobSourceAdapter {

    static final String BASE = "https://boards-api.greenhouse.io/v1/boards/";

    private final ObjectMapper json;

    public GreenhouseAdapter(ObjectMapper json) {
        this.json = json;
    }

    @Override
    public SourceType type() {
        return SourceType.GREENHOUSE;
    }

    @Override
    public String apiHost() {
        return "boards-api.greenhouse.io";
    }

    @Override
    public FetchResult fetch(CompanySource source, FetchContext ctx) {
        String token = requiredConfig(source.config(), "boardToken");
        // Without content=true the board is ~10x smaller: titles, locations and offices only.
        URI uri = URI.create(BASE + URLEncoder.encode(token, StandardCharsets.UTF_8)
                + (ctx.withDescriptions() ? "/jobs?content=true" : "/jobs"));
        try {
            var res = ctx.http().get(uri, ctx.conditionalHeaders(source));
            var early = HttpResponses.nonSuccess(res);
            return early.orElseGet(() -> HttpResponses.success(parse(res.body()), res));
        } catch (IOException e) {
            return FetchResult.Failure.of(e.getClass().getSimpleName() + ": " + e.getMessage(), true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return FetchResult.Failure.of("interrupted", true);
        }
    }

    List<RawJob> parse(String body) {
        try {
            JsonNode root = json.readTree(body);
            var out = new ArrayList<RawJob>();
            for (JsonNode j : root.path("jobs")) {
                var extra = new HashMap<String, String>();
                // Offices are often cleaner than the free-text location ("N/A", "LOCATION" occur in the wild).
                var offices = texts(j.get("offices"), "name");
                if (!offices.isEmpty()) extra.put(RawJob.Extra.LOCATION_FALLBACK, String.join("; ", offices));
                var departments = texts(j.get("departments"), "name");
                if (!departments.isEmpty()) extra.put(RawJob.Extra.DEPARTMENT, departments.getFirst());
                String company = text(j, "company_name");
                if (company != null) extra.put(RawJob.Extra.COMPANY_NAME, company);

                // `content` is HTML that has been entity-escaped once more; unescape back to HTML.
                String content = text(j, "content");
                String html = content == null ? null : Parser.unescapeEntities(content, false);

                String published = text(j, "first_published");
                out.add(new RawJob(
                        text(j, "id"),
                        text(j, "title"),
                        text(j, "absolute_url"),
                        text(j, "location", "name"),
                        html,
                        isoInstant(published != null ? published : text(j, "updated_at")),
                        null,
                        extra));
            }
            return out;
        } catch (IOException e) {
            throw new IllegalStateException("Unparseable Greenhouse response", e);
        }
    }
}
