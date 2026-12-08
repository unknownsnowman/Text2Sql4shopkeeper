package shopkeeper.platform;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.PostConstruct;
import jakarta.servlet.http.HttpServletRequest;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import java.io.IOException;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/v1/queries")
final class QueryController {
    record Submission(String query) {}
    record Clarification(String option) {}

    private static final Logger LOG = LoggerFactory.getLogger(QueryController.class);
    private final Map<String, QueryJob> jobs = new LinkedHashMap<>();
    private final ThreadPoolExecutor workers;
    private final PlannerClient planner;
    private final Warehouse warehouse;
    private final UsageLedger usage;
    private final ObjectNode catalog;
    private final QueryIdentity identity;
    private final TaskStore store;
    private final Tracer tracer;
    private final MeterRegistry metrics;

    QueryController(ObjectMapper mapper, PlannerClient planner, Warehouse warehouse, UsageLedger usage,
                    QueryIdentity identity, TaskStore store, Tracer tracer, MeterRegistry metrics,
                    @Value("${shop.query.workers}") int workerCount) throws IOException {
        this.planner = planner;
        this.warehouse = warehouse;
        this.usage = usage;
        this.identity = identity;
        this.store = store;
        this.tracer = tracer;
        this.metrics = metrics;
        try (var stream = new ClassPathResource("orders.json").getInputStream()) {
            catalog = (ObjectNode) mapper.readTree(stream);
        }
        var knownRegions = catalog.path("dimensions").path("region").path("values");
        if (identity.configuredRegions().stream().anyMatch(region -> !QueryCompiler.contains(knownRegions, region))) {
            throw new IllegalArgumentException("Unknown region in SHOP_ALLOWED_REGIONS");
        }
        if (workerCount < 1) {
            throw new IllegalArgumentException("SHOP_QUERY_WORKERS must be positive");
        }
        workers = new ThreadPoolExecutor(
            workerCount, workerCount, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(32)
        );
        LOG.info("Query worker pool configured workers={}", workerCount);
    }

    @PostConstruct
    void recover() {
        for (var state : store.interrupted()) {
            new QueryJob(state, store, usage).finish("failed",
                Map.of("type", "error", "message", "服务重启中断了查询，请重新提交。"));
        }
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    Map<String, String> submit(@RequestBody Submission input,
                              HttpServletRequest request,
                              @RequestHeader(value = "Idempotency-Key", defaultValue = "") String key) {
        return enqueue(input.query(), key, null, null, identity.require(request));
    }

    @PostMapping("/{id}/clarify")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Map<String, String> clarify(@PathVariable String id, @RequestBody Clarification input,
                               HttpServletRequest request) {
        var access = identity.require(request);
        var parent = find(id, access);
        // Keep the same region boundary for every attempt in a root query.
        return enqueue(parent.question(), "", parent.root(), parent.clarify(input.option()),
            new QueryIdentity.Access(access.owner(), access.name(), parent.regions()));
    }

    @GetMapping
    List<Map<String, Object>> history(HttpServletRequest request,
                                      @RequestParam(defaultValue = "0") int offset,
                                      @RequestParam(defaultValue = "20") int limit) {
        var access = identity.require(request);
        if (offset < 0 || limit < 1 || limit > 100) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return store.history(access.owner(), limit, offset).stream()
            .filter(state -> access.regions().containsAll(state.regions()))
            .map(state -> Map.<String, Object>of("queryId", state.id(), "query", state.question(),
                "status", state.status(), "createdAt", state.created())).toList();
    }

    @GetMapping("/{id}")
    Map<String, Object> get(@PathVariable String id,
                           HttpServletRequest request) {
        var job = find(id, identity.require(request));
        var snapshot = new LinkedHashMap<>(job.snapshot());
        snapshot.put("usage", usage.read(job.root(), true));
        return snapshot;
    }

    @GetMapping(path = "/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter events(@PathVariable String id,
                      HttpServletRequest request,
                      @RequestHeader(value = "Last-Event-ID", defaultValue = "0") long after) {
        return find(id, identity.require(request)).subscribe(after);
    }

    @PostMapping("/{id}/cancel")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void cancel(@PathVariable String id,
                HttpServletRequest request) {
        var job = find(id, identity.require(request));
        var statement = job.cancel();
        LOG.atInfo().addKeyValue("queryId", id).addKeyValue("principal", job.owner()).log("Query cancellation requested");
        if ("cancelled".equals(job.status())) {
            synchronized (this) { jobs.remove(id); }
        }
        if (statement != null) {
            Thread.startVirtualThread(() -> {
                try {
                    statement.cancel();
                } catch (SQLException exception) {
                    LOG.warn("Warehouse cancellation failed queryId={} sqlState={}", id, exception.getSQLState());
                }
            });
        }
    }

    private synchronized Map<String, String> enqueue(String rawQuestion, String key, String root, String confirmation,
                                                      QueryIdentity.Access access) {
        String question = rawQuestion == null ? "" : rawQuestion.strip();
        if (question.isEmpty() || question.length() > 2000 || key.length() > 128) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入有效的查询问题。");
        }
        var existing = store.byKey(access.owner(), key);
        if (existing != null) {
            if (!access.regions().containsAll(existing.regions())) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            }
            if (!existing.question().equals(question)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT);
            }
            return Map.of("queryId", existing.id());
        }
        if (jobs.size() >= 256) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        }
        var saved = QueryJob.initial(question, access.owner(), root, confirmation, access.regions());
        store.create(saved, key);
        var job = new QueryJob(saved, store, usage);
        var parentSpan = tracer.currentSpan();
        jobs.put(job.id(), job);
        try {
            job.setTask(workers.submit(() -> runTraced(job, parentSpan)));
        } catch (RejectedExecutionException exception) {
            jobs.remove(job.id());
            job.finish("failed", Map.of("type", "error", "message", "查询队列已满，请重新提交。"));
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        }
        LOG.atInfo().addKeyValue("queryId", job.id()).addKeyValue("rootQueryId", job.root())
            .addKeyValue("principal", job.owner()).log("Query accepted");
        return Map.of("queryId", job.id());
    }

    private void runTraced(QueryJob job, Span parentSpan) {
        var span = tracer.nextSpan(parentSpan).name("query.execute").start();
        span.tag("shopkeeper.query.id", job.id());
        try (var scope = tracer.withSpan(span)) {
            run(job);
        } catch (RuntimeException error) {
            span.error(error);
            LOG.error("Query worker stopped queryId={} error={}", job.id(), error.getClass().getSimpleName());
        } finally {
            span.tag("shopkeeper.query.status", job.status());
            span.end();
            synchronized (this) { jobs.remove(job.id()); }
        }
    }

    private void run(QueryJob job) {
        long started = System.nanoTime();
        var regions = new LinkedHashSet<>(job.regions());
        var scopedCatalog = catalog.deepCopy();
        var values = ((ObjectNode) scopedCatalog.path("dimensions").path("region")).putArray("values");
        regions.forEach(values::add);
        String step = "生成查询计划";
        String feedback = null;
        int returnedRows = 0;
        try {
            job.start();
            for (int attempt = 0; attempt < 2 && job.active(); attempt++) {
                step = "生成查询计划";
                job.progress(step, "running");
                var response = planner.plan(job.question(), scopedCatalog, feedback, job.root(), job.confirmation());
                if (!job.active()) {
                    return;
                }
                job.progress(step, "success");
                if ("needs_clarification".equals(response.status()) || "unsupported".equals(response.status())) {
                    job.finish(response.status(), Map.of("type", response.status(),
                        "message", response.message(), "options",
                        response.options() == null ? List.of() : response.options()));
                    return;
                }
                if (!"ready".equals(response.status())) {
                    throw new IOException("Unknown planner outcome");
                }
                step = "校验查询计划";
                job.progress(step, "running");
                QueryCompiler.Statement statement;
                try {
                    statement = QueryCompiler.compile(response.plan(), scopedCatalog, regions);
                } catch (IllegalArgumentException exception) {
                    job.progress(step, "error");
                    feedback = exception.getMessage();
                    if (attempt == 1) {
                        job.finish("unsupported", Map.of("type", "unsupported",
                            "message", feedback, "options", List.of()));
                    }
                    continue;
                }
                job.progress(step, "success");
                step = "执行数仓查询";
                job.progress(step, "running");
                List<Map<String, Object>> rows;
                var database = tracer.nextSpan().name("warehouse.query").start();
                try (var scope = tracer.withSpan(database)) {
                    rows = warehouse.execute(statement, job);
                } catch (SQLException error) {
                    database.tag("error.type", error.getClass().getSimpleName());
                    throw error;
                } finally {
                    database.end();
                }
                returnedRows = rows.size();
                job.progress(step, "success");
                job.finish("succeeded", Map.of("type", "result", "data", rows,
                    "semanticVersion", catalog.path("version").asText(), "regions", regions));
                return;
            }
        } catch (InterruptedException exception) {
            job.finish("cancelled", Map.of("type", "cancelled", "message", "查询已取消。"));
            Thread.currentThread().interrupt();
        } catch (IOException | SQLException | RuntimeException exception) {
            var failure = LOG.atWarn().addKeyValue("queryId", job.id())
                .addKeyValue("stage", step).addKeyValue("errorType", exception.getClass().getSimpleName());
            if (exception instanceof SQLException sqlError) {
                failure.addKeyValue("sqlState", sqlError.getSQLState())
                    .addKeyValue("vendorCode", sqlError.getErrorCode());
            }
            failure.log("Query failed");
            job.progress(step, "error");
            job.finish("failed", Map.of("type", "error", "message",
                "查询未完成，请稍后重试。查询编号 " + job.id()));
        } finally {
            if (!job.active()) {
                job.finish("cancelled", Map.of("type", "cancelled", "message", "查询任务已停止。"));
            }
            LOG.atInfo().addKeyValue("queryId", job.id()).addKeyValue("rootQueryId", job.root())
                .addKeyValue("principal", job.owner()).addKeyValue("semanticVersion", catalog.path("version").asText())
                .addKeyValue("regions", regions).addKeyValue("status", job.status())
                .addKeyValue("durationMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
                .addKeyValue("rows", returnedRows).log("Query completed");
            metrics.timer("shopkeeper.query.duration", "status", job.status())
                .record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
        }
    }

    private synchronized QueryJob find(String id, QueryIdentity.Access access) {
        QueryJob job = jobs.get(id);
        if (job == null) {
            var persisted = store.find(id, access.owner());
            if (persisted != null) job = new QueryJob(persisted, store, usage);
        }
        if (job == null || !access.owner().equals(job.owner()) || !access.regions().containsAll(job.regions())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return job;
    }

    @PreDestroy
    void stop() {
        workers.shutdownNow();
    }
}
