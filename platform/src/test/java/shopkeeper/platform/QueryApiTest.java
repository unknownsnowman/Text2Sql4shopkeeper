package shopkeeper.platform;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
    "SHOP_API_TOKEN=test-token", "SHOP_ALLOWED_REGIONS=华东",
    "SHOP_PLATFORM_JDBC_URL=jdbc:h2:mem:platform-api;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "management.server.port=0",
    "SHOP_DW_JDBC_URL=jdbc:h2:mem:queryapi;MODE=MySQL;DATABASE_TO_LOWER=TRUE;NON_KEYWORDS=YEAR,MONTH,DAY;DB_CLOSE_DELAY=-1",
    "SHOP_DW_USERNAME=sa", "SHOP_DW_PASSWORD=test"
})
@AutoConfigureMockMvc
class QueryApiTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @MockitoBean PlannerClient planner;
    @Autowired QueryController controller;
    @Autowired QueryIdentity identity;
    @Autowired TaskStore store;
    static final String URL = "/api/v1/queries";
    static final String TOKEN = "Bearer test-token";

    @BeforeAll
    static void seed() throws Exception {
        String seed = Files.readString(Path.of("../docker/mysql/dw.sql"));
        try (var connection = DriverManager.getConnection(
                 "jdbc:h2:mem:queryapi;MODE=MySQL;DATABASE_TO_LOWER=TRUE;NON_KEYWORDS=YEAR,MONTH,DAY;DB_CLOSE_DELAY=-1", "sa", "test");
             var statement = connection.createStatement()) {
            statement.execute(seed.substring(seed.indexOf("DROP TABLE")));
        }
    }

    @Test
    void authorizedQueryReturnsResultAndSupportsEventReplay() throws Exception {
        when(planner.plan(eq("各地区GMV"), any(), isNull(), anyString(), isNull())).thenAnswer(call -> {
            var catalog = call.getArgument(1, com.fasterxml.jackson.databind.JsonNode.class);
            assertThat(catalog.path("dimensions").path("region").path("values").toString())
                .isEqualTo("[\"华东\"]");
            return new PlannerClient.Response("ready", new QueryCompiler.Plan(
                "orders", List.of("gmv"), List.of("region"), List.of(),
                List.of(new QueryCompiler.Sort("gmv", "desc")), 10
            ), null, List.of());
        });
        mvc.perform(post(URL).contentType("application/json").content("{\"query\":\"各地区GMV\"}"))
            .andExpect(status().isUnauthorized());
        String query = "{\"query\":\"各地区GMV\"}";
        var submission = post(URL).header("Authorization", TOKEN).header("Idempotency-Key", "query-key")
            .contentType("application/json").content(query.getBytes(StandardCharsets.UTF_8));
        var response = mvc.perform(submission).andExpect(status().isAccepted()).andReturn().getResponse();
        String id = mapper.readTree(response.getContentAsString()).path("queryId").asText();
        mvc.perform(submission).andExpect(jsonPath("$.queryId").value(id));
        String path = URL + "/" + id;
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
            mvc.perform(get(path).header("Authorization", TOKEN)).andExpect(jsonPath("$.status").value("succeeded"))
        );
        mvc.perform(get(path).header("Authorization", TOKEN))
            .andExpect(jsonPath("$.events[6].data[0].gmv").value(107373.0))
            .andExpect(jsonPath("$.events[6].data[0].region").value("华东"));
        var sse = mvc.perform(get(path + "/events").header("Authorization", TOKEN)
            .header("Last-Event-ID", "6")).andExpect(request().asyncStarted()).andReturn();
        var replay = mvc.perform(asyncDispatch(sse)).andExpect(status().isOk()).andReturn().getResponse();
        assertThat(replay.getContentAsString(StandardCharsets.UTF_8))
            .contains("id:7", "\"type\":\"result\"", "华东")
            .doesNotContain("id:6");
        mvc.perform(get(URL).header("Authorization", TOKEN))
            .andExpect(jsonPath("$[0].queryId").value(id));
    }

    @Test
    void startupRecoveryMarksInterruptedTasksAndProtectsOtherOwners() throws Exception {
        var req = new org.springframework.mock.web.MockHttpServletRequest();
        req.addHeader("Authorization", TOKEN);
        var own = QueryJob.initial("旧任务", identity.require(req).owner(), null, null, List.of("华东"));
        var other = QueryJob.initial("其他用户的任务", "another", null, null, List.of("华东"));
        store.create(own, "");
        store.create(other, "");
        controller.recover();
        mvc.perform(get(URL + "/" + own.id()).header("Authorization", TOKEN))
            .andExpect(jsonPath("$.status").value("failed"))
            .andExpect(jsonPath("$.events[0].type").value("error"));
        mvc.perform(get(URL + "/" + other.id()).header("Authorization", TOKEN))
            .andExpect(status().isNotFound());
        mvc.perform(get(URL + "/" + other.id() + "/events").header("Authorization", TOKEN))
            .andExpect(status().isNotFound());
    }

    @Test
    void cancelInterruptsActivePlanningAndRecordsTerminalState() throws Exception {
        var started = new CountDownLatch(1);
        var hold = new CountDownLatch(1);
        when(planner.plan(eq("取消测试"), any(), isNull(), anyString(), isNull())).thenAnswer(call -> {
            started.countDown();
            hold.await(10, TimeUnit.SECONDS);
            return new PlannerClient.Response("unsupported", null, "查询已结束", List.of());
        });
        var result = mvc.perform(post(URL).header("Authorization", TOKEN).contentType("application/json")
            .content("{\"query\":\"取消测试\"}")).andExpect(status().isAccepted()).andReturn();
        String id = mapper.readTree(result.getResponse().getContentAsString()).path("queryId").asText();
        String path = URL + "/" + id;
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        mvc.perform(post(path + "/cancel").header("Authorization", TOKEN)).andExpect(status().isAccepted());
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
            mvc.perform(get(path).header("Authorization", TOKEN)).andExpect(jsonPath("$.status").value("cancelled"))
        );
    }
}
