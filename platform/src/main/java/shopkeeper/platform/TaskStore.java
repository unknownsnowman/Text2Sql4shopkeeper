package shopkeeper.platform;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.stereotype.Repository;

@Repository
@DependsOnDatabaseInitialization
class TaskStore {
    record State(String id, String question, String owner, String root, String confirmation,
                 List<String> regions, Instant created, Instant ended, String status,
                 List<Map<String, Object>> events) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    TaskStore(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    void create(State state, String key) {
        jdbc.update("INSERT INTO query_tasks (id, owner_id, idempotency_key, created_at, status, snapshot) VALUES (?, ?, ?, ?, ?, ?)",
            state.id(), state.owner(), key.isBlank() ? null : key, state.created().toEpochMilli(),
            state.status(), encode(state));
    }

    void save(State state) {
        jdbc.update("UPDATE query_tasks SET status = ?, snapshot = ? WHERE id = ?",
            state.status(), encode(state), state.id());
    }

    State find(String id, String owner) {
        return states("SELECT snapshot FROM query_tasks WHERE id = ? AND owner_id = ?", id, owner)
            .stream().findFirst().orElse(null);
    }

    State byKey(String owner, String key) {
        if (key.isBlank()) return null;
        return states("SELECT snapshot FROM query_tasks WHERE owner_id = ? AND idempotency_key = ?", owner, key)
            .stream().findFirst().orElse(null);
    }

    List<State> history(String owner, int limit, int offset) {
        return states("SELECT snapshot FROM query_tasks WHERE owner_id = ? ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?",
            owner, limit, offset);
    }

    List<State> interrupted() {
        return states("SELECT snapshot FROM query_tasks WHERE status IN ('queued', 'running', 'cancelling')");
    }

    private List<State> states(String sql, Object... arguments) {
        return jdbc.query(sql, (row, index) -> {
            try {
                return mapper.readerFor(State.class).with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .readValue(row.getString("snapshot"));
            } catch (JsonProcessingException error) {
                throw new IllegalStateException("Cannot decode query state", error);
            }
        }, arguments);
    }

    private String encode(State state) {
        try {
            return mapper.writeValueAsString(state);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Cannot encode query state", error);
        }
    }
}
