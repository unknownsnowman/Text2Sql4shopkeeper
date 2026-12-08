package shopkeeper.platform;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
final class UsageLedger {
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record Event(UUID queryId, UUID callId, String kind, String stage, String model,
                 Long inputTokens, Long outputTokens, Long totalTokens, Long cachedInputTokens,
                 Long cacheHits, Long cacheLookups) {}

    private final ObjectMapper mapper;
    private final Path directory;
    private final String token;
    private final JdbcTemplate jdbc;

    UsageLedger(ObjectMapper mapper, Environment environment, JdbcTemplate jdbc) {
        this.mapper = mapper;
        this.jdbc = jdbc;
        directory = Path.of(environment.getProperty("SHOP_USAGE_DIR", "data/usage"));
        token = environment.getProperty("SHOP_AGENT_TOKEN", "");
    }

    @PostMapping("/internal/v1/usage")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    synchronized void record(@RequestBody Event event,
                             @RequestHeader(value = "Authorization", defaultValue = "") String supplied)
        throws IOException {
        if (token.isBlank() || !MessageDigest.isEqual(("Bearer " + token).getBytes(StandardCharsets.UTF_8),
                supplied.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        if (!valid(event)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid usage event");
        }
        String root = event.queryId().toString();
        String call = event.callId().toString();
        try {
            jdbc.update("INSERT INTO query_usage (root_id, call_id, payload) VALUES (?, ?, ?)",
                root, call, mapper.writeValueAsString(event));
        } catch (DuplicateKeyException duplicate) {
            var payload = jdbc.queryForObject("SELECT payload FROM query_usage WHERE root_id = ? AND call_id = ?",
                String.class, root, call);
            if (!event.equals(mapper.readValue(payload, Event.class))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT);
            }
        }
    }

    private boolean valid(Event event) {
        if (event.queryId() == null || event.callId() == null) return false;
        if ("embedding".equals(event.kind())) return counted(event.cacheLookups(), event.cacheHits());
        if (!"model".equals(event.kind()) || event.stage() == null || event.model() == null) return false;
        if (event.inputTokens() == null) {
            return event.outputTokens() == null && event.totalTokens() == null && event.cachedInputTokens() == null;
        }
        return counted(event.totalTokens(), event.inputTokens()) && counted(event.totalTokens(), event.outputTokens())
            && (event.cachedInputTokens() == null || counted(event.inputTokens(), event.cachedInputTokens()));
    }

    private boolean counted(Long total, Long count) {
        return total != null && count != null && count >= 0 && count <= total;
    }

    Map<String, Object> read(String root, boolean includeCalls) {
        var folder = directory.resolve(root);
        var calls = new LinkedHashMap<UUID, Event>();
        try {
            // Read legacy events while new events use the platform database.
            if (Files.isDirectory(folder)) {
                try (var files = Files.list(folder)) {
                    for (var file : files.filter(path -> path.getFileName().toString().endsWith(".json")).sorted().toList()) {
                        var event = mapper.readValue(file.toFile(), Event.class);
                        calls.put(event.callId(), event);
                    }
                }
            }
            for (String payload : jdbc.queryForList(
                "SELECT payload FROM query_usage WHERE root_id = ? ORDER BY call_id", String.class, root)) {
                var event = mapper.readValue(payload, Event.class);
                calls.put(event.callId(), event);
            }
        } catch (IOException | DataAccessException exception) {
            return Map.of("available", false);
        }
        var summary = summarize(new ArrayList<>(calls.values()));
        if (includeCalls) summary.put("calls", new ArrayList<>(calls.values()));
        return summary;
    }

    static Map<String, Object> summarize(List<Event> calls) {
        long input = 0, output = 0, total = 0, cached = 0, covered = 0, hits = 0, lookups = 0;
        int known = 0, unknown = 0, cacheKnown = 0;
        for (var call : calls) {
            if ("embedding".equals(call.kind())) {
                hits += call.cacheHits();
                lookups += call.cacheLookups();
            } else if (call.inputTokens() == null) {
                unknown++;
            } else {
                known++;
                input += call.inputTokens();
                output += call.outputTokens();
                total += call.totalTokens();
                if (call.cachedInputTokens() != null) {
                    cacheKnown++;
                    cached += call.cachedInputTokens();
                    covered += call.inputTokens();
                }
            }
        }
        var result = new LinkedHashMap<String, Object>();
        result.put("available", true);
        result.put("inputTokens", input);
        result.put("outputTokens", output);
        result.put("totalTokens", total);
        result.put("knownCalls", known);
        result.put("unknownCalls", unknown);
        result.put("cacheReportedCalls", cacheKnown);
        result.put("promptCacheHitRate", covered == 0 ? null : (double) cached / covered);
        result.put("embeddingCacheHitRate", lookups == 0 ? null : (double) hits / lookups);
        result.put("embeddingCacheHits", hits);
        result.put("embeddingCacheLookups", lookups);
        return result;
    }
}
