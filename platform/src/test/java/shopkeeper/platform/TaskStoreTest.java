package shopkeeper.platform;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

class TaskStoreTest {
    @Test
    void persistsEventsClarificationAndIdempotencyAcrossReopen(@TempDir Path folder) {
        String url = "jdbc:h2:file:" + folder.resolve("tasks") + ";MODE=MySQL";
        var first = new DriverManagerDataSource(url, "sa", "");
        Flyway.configure().dataSource(first).load().migrate();
        var mapper = new ObjectMapper().findAndRegisterModules();
        var jdbc = new JdbcTemplate(first);
        var store = new TaskStore(jdbc, mapper);
        var usage = new UsageLedger(mapper, new MockEnvironment(), jdbc);
        var initial = QueryJob.initial("查销售额", "alice", null, null, List.of("华东"));
        store.create(initial, "key");
        var job = new QueryJob(initial, store, usage);
        job.start();
        job.progress("生成查询计划", "running");
        job.finish("needs_clarification", Map.of("type", "needs_clarification", "options", List.of("GMV")));
        store.create(QueryJob.initial("查销量", "bob", null, null, List.of("华北")), "key");

        var reopened = new TaskStore(new JdbcTemplate(new DriverManagerDataSource(url, "sa", "")), mapper);
        var saved = reopened.find(job.id(), "alice");
        assertThat(saved.events()).hasSize(2);
        assertThat(new QueryJob(saved, reopened, usage).clarify("GMV")).isEqualTo("GMV");
        assertThat(reopened.find(job.id(), "bob")).isNull();
        assertThat(reopened.byKey("alice", "key").id()).isEqualTo(job.id());
        assertThat(reopened.byKey("bob", "key").id()).isNotEqualTo(job.id());
        assertThat(reopened.history("alice", 10, 0)).containsExactly(saved);
        assertThat(reopened.interrupted()).extracting(TaskStore.State::owner).containsExactly("bob");
    }
}
