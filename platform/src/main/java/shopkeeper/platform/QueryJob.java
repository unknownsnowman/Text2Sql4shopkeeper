package shopkeeper.platform;

import java.io.IOException;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Future;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

final class QueryJob {
    private final String id;
    private final String question;
    private final String owner;
    private final String root;
    private final String confirmation;
    private final UsageLedger usage;
    private final TaskStore store;
    private final List<String> regions;
    private final Instant created;
    private final List<Map<String, Object>> events = new ArrayList<>();
    private final List<SseEmitter> subscribers = new ArrayList<>();
    private String status = "queued";
    private Future<?> task;
    private PreparedStatement statement;
    private Instant ended;

    QueryJob(TaskStore.State saved, TaskStore store, UsageLedger usage) {
        this.id = saved.id();
        this.question = saved.question();
        this.owner = saved.owner();
        this.root = saved.root();
        this.confirmation = saved.confirmation();
        this.regions = saved.regions();
        this.created = saved.created();
        this.ended = saved.ended();
        this.status = saved.status();
        this.events.addAll(saved.events());
        this.store = store;
        this.usage = usage;
    }

    static TaskStore.State initial(String question, String owner, String root, String confirmation, List<String> regions) {
        String id = UUID.randomUUID().toString();
        return new TaskStore.State(id, question, owner, root == null ? id : root, confirmation,
            List.copyOf(regions), Instant.now(), null, "queued", List.of());
    }

    String id() { return id; }
    String question() { return question; }
    String owner() { return owner; }
    String root() { return root; }
    String confirmation() { return confirmation; }
    List<String> regions() { return regions; }
    synchronized String status() { return status; }

    synchronized void start() {
        if (active()) persist("running", null, null);
    }

    synchronized void setTask(Future<?> task) {
        this.task = task;
        if ("cancelled".equals(status)) {
            task.cancel(true);
        }
    }

    synchronized boolean attach(PreparedStatement statement) {
        if (!active()) {
            return false;
        }
        this.statement = statement;
        return true;
    }

    synchronized void detach(PreparedStatement statement) {
        if (this.statement == statement) {
            this.statement = null;
        }
    }

    synchronized boolean active() { return ended == null && !"cancelling".equals(status); }

    synchronized void progress(String step, String state) {
        if (active()) {
            persist(status, null, Map.of("type", "progress", "step", step, "status", state));
        }
    }

    synchronized void finish(String state, Map<String, Object> event) {
        if (ended == null) {
            if ("cancelling".equals(status)) {
                state = "cancelled";
                event = Map.of("type", "cancelled", "message", "查询任务已停止。");
            }
            var terminal = new LinkedHashMap<>(event);
            terminal.put("usage", usage.read(root, false));
            persist(state, Instant.now(), terminal);
            var disconnected = List.copyOf(subscribers);
            subscribers.clear();
            disconnected.forEach(SseEmitter::complete);
        }
    }

    synchronized PreparedStatement cancel() {
        if (!active()) {
            return null;
        }
        boolean queued = "queued".equals(status);
        persist("cancelling", null, null);
        if (queued) {
            finish("cancelled", Map.of("type", "cancelled", "message", "查询已取消。"));
        }
        if (task != null) {
            task.cancel(true);
        }
        return statement;
    }

    synchronized Map<String, Object> snapshot() {
        return Map.of("queryId", id, "rootQueryId", root, "status", status, "createdAt", created,
            "events", List.copyOf(events));
    }

    synchronized String clarify(String option) {
        if (!"needs_clarification".equals(status)
            || !((List<?>) events.getLast().get("options")).contains(option)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "澄清选项无效。");
        }
        return option;
    }

    synchronized SseEmitter subscribe(long after) {
        if (subscribers.size() >= 4) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        }
        if (after < 0 || after > events.size()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        var emitter = new SseEmitter(90_000L);
        emitter.onCompletion(() -> remove(emitter));
        emitter.onTimeout(() -> { remove(emitter); emitter.complete(); });
        emitter.onError(error -> remove(emitter));
        for (int i = (int) after; i < events.size(); i++) {
            if (!send(emitter, i + 1, events.get(i))) {
                emitter.complete();
                return emitter;
            }
        }
        if (ended == null) {
            subscribers.add(emitter);
        } else {
            emitter.complete();
        }
        return emitter;
    }

    private synchronized void remove(SseEmitter emitter) {
        subscribers.remove(emitter);
    }

    private void persist(String state, Instant finished, Map<String, Object> event) {
        var next = new ArrayList<>(events);
        if (event != null) next.add(event);
        store.save(new TaskStore.State(id, question, owner, root, confirmation, regions, created, finished, state, next));
        status = state;
        ended = finished;
        if (event == null) return;
        events.add(event);
        for (var emitter : List.copyOf(subscribers)) {
            if (!send(emitter, events.size(), event)) {
                subscribers.remove(emitter);
                emitter.complete();
            }
        }
    }

    private boolean send(SseEmitter emitter, int sequence, Map<String, Object> event) {
        try {
            emitter.send(SseEmitter.event().id(Integer.toString(sequence)).data(event));
            return true;
        } catch (IOException | IllegalStateException exception) {
            return false;
        }
    }
}
