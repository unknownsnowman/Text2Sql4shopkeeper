package shopkeeper.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
final class PlannerClient {
    record Response(String status, QueryCompiler.Plan plan, String message, List<String> options) {}

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ObjectMapper mapper;
    private final URI endpoint;
    private final String token;
    private final ZoneId businessZone;
    private final String tenant;
    private final Tracer tracer;
    private final Propagator propagator;

    PlannerClient(ObjectMapper mapper, Environment environment, Tracer tracer, Propagator propagator) {
        this.mapper = mapper;
        this.tracer = tracer;
        this.propagator = propagator;
        endpoint = URI.create(environment.getProperty("SHOP_AGENT_URL",
            "http://127.0.0.1:8000/internal/v1/plan"));
        token = environment.getProperty("SHOP_AGENT_TOKEN", "");
        businessZone = ZoneId.of(environment.getProperty("SHOP_PLATFORM_TIMEZONE", "Asia/Shanghai"));
        tenant = environment.getProperty("SHOP_TENANT_ID", "demo");
    }

    Response plan(String question, JsonNode catalog, String feedback, String rootQueryId, String confirmation)
        throws IOException, InterruptedException {
        if (token.isBlank()) {
            throw new IOException("Agent token is missing");
        }
        var payload = new LinkedHashMap<String, Object>();
        payload.put("query", question);
        payload.put("business_date", LocalDate.now(businessZone).toString());
        payload.put("catalog", catalog);
        payload.put("tenant", tenant);
        payload.put("query_id", rootQueryId);
        if (feedback != null) {
            payload.put("feedback", feedback);
        }
        if (confirmation != null) {
            payload.put("confirmation", confirmation);
        }
        var request = HttpRequest.newBuilder(endpoint)
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + token)
            .header("X-Query-ID", rootQueryId)
            .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload)));
        var span = tracer.nextSpan().name("agent.plan").start();
        try (var scope = tracer.withSpan(span)) {
            propagator.inject(span.context(), request, HttpRequest.Builder::setHeader);
            var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            span.tag("http.response.status_code", Integer.toString(response.statusCode()));
            if (response.statusCode() != 200) {
                throw new IOException("Planner returned HTTP " + response.statusCode());
            }
            return mapper.readValue(response.body(), Response.class);
        } catch (IOException | InterruptedException error) {
            span.error(error);
            throw error;
        } finally {
            span.end();
        }
    }
}
