package shopkeeper.platform;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.*;

class UsageLedgerTest {
    @Test
    void persistsDeduplicatedUsageAndComputesWeightedRates(@TempDir Path directory) throws Exception {
        var env = new MockEnvironment().withProperty("SHOP_USAGE_DIR", directory.toString())
            .withProperty("SHOP_AGENT_TOKEN", "secret");
        var database = new DriverManagerDataSource("jdbc:h2:file:" + directory.resolve("platform") + ";MODE=MySQL", "sa", "");
        Flyway.configure().dataSource(database).load().migrate();
        var jdbc = new JdbcTemplate(database);
        var ledger = new UsageLedger(new ObjectMapper(), env, jdbc);
        var root = UUID.randomUUID();
        var events = List.of(
            new UsageLedger.Event(root, UUID.randomUUID(), "model", "planner", "test",
                8000L, 10L, 8010L, 6000L, null, null),
            new UsageLedger.Event(root, UUID.randomUUID(), "model", "executor", "test",
                2000L, 10L, 2010L, 0L, null, null),
            new UsageLedger.Event(root, UUID.randomUUID(), "model", "executor", "test",
                5000L, 10L, 5010L, null, null, null),
            new UsageLedger.Event(root, UUID.randomUUID(), "model", "executor", "test",
                null, null, null, null, null, null),
            new UsageLedger.Event(root, UUID.randomUUID(), "embedding", null, null,
                null, null, null, null, 7L, 10L)
        );
        for (var event : events) {
            ledger.record(event, "Bearer secret");
            ledger.record(event, "Bearer secret");
        }
        var restored = new UsageLedger(new ObjectMapper(), env, jdbc).read(root.toString(), true);
        assertEquals(15000L, restored.get("inputTokens"));
        assertEquals(15030L, restored.get("totalTokens"));
        assertEquals(1, restored.get("unknownCalls"));
        assertEquals(2, restored.get("cacheReportedCalls"));
        assertEquals(0.6, restored.get("promptCacheHitRate"));
        assertEquals(0.7, restored.get("embeddingCacheHitRate"));
        assertEquals(5, ((List<?>) restored.get("calls")).size());
    }
}
