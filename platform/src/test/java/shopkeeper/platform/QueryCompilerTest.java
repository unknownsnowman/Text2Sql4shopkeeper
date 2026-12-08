package shopkeeper.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class QueryCompilerTest {
    private final JsonNode catalog;
    private final Set<String> regions = Set.of("华东", "华南", "华北", "西南", "华中");

    QueryCompilerTest() throws Exception {
        try (var input = getClass().getResourceAsStream("/orders.json")) {
            catalog = new ObjectMapper().readTree(input);
        }
    }

    @Test
    void exampleQuestionsMatchWarehouseSeed() throws Exception {
        var quarter = List.of(
            new QueryCompiler.Filter("order_date", "gte", "2025-01-01"),
            new QueryCompiler.Filter("order_date", "lt", "2025-04-01")
        );
        assertEquals(List.of(
            "华东|107373.00", "华南|70202.00", "华北|41099.50", "西南|31528.00", "华中|28957.00"
        ), execute(query("region", List.of("gmv"), quarter, 100), regions));

        var march = List.of(
            new QueryCompiler.Filter("order_date", "gte", "2025-03-01"),
            new QueryCompiler.Filter("order_date", "lt", "2025-04-01")
        );
        assertEquals("手机数码|10|62190.00",
            execute(query("category", List.of("units_sold", "gmv"), march, 100), regions).getFirst());

        var east = new ArrayList<>(quarter);
        east.add(new QueryCompiler.Filter("region", "eq", "华东"));
        var products = execute(query("product", List.of("gmv"), east, 5), regions);
        assertEquals(5, products.size());
        assertEquals("Galaxy S24 Ultra|28497.00", products.getFirst());
        assertEquals("黄金|34|100178.50",
            execute(query("member_level", List.of("order_count", "gmv"), quarter, 100), regions).getFirst());

        assertEquals(List.of("华东|107373.00"),
            execute(query("region", List.of("gmv"), quarter, 100), Set.of("华东")));
        var average = new QueryCompiler.Plan("orders", List.of("aov"), List.of(),
            quarter, List.of(), 1);
        assertEquals(List.of("2427.47"), execute(average, regions));

        var future = List.of(new QueryCompiler.Filter("order_date", "gte", "2030-01-01"));
        assertTrue(execute(query("region", List.of("gmv"), future, 100), regions).isEmpty());
    }

    @Test
    void rejectsUnpublishedFieldsAndEmptyScope() {
        var invalid = query("region", List.of("unknown"), List.of(), 100);
        assertThrows(IllegalArgumentException.class, () -> QueryCompiler.compile(invalid, catalog, regions));
        var valid = query("region", List.of("gmv"), List.of(), 100);
        assertThrows(IllegalArgumentException.class, () -> QueryCompiler.compile(valid, catalog, Set.of()));
    }

    private static QueryCompiler.Plan query(String dimension, List<String> metrics,
                                             List<QueryCompiler.Filter> filters, int limit) {
        return new QueryCompiler.Plan("orders", metrics, List.of(dimension), filters,
            List.of(new QueryCompiler.Sort("gmv", "desc")), limit);
    }

    private List<String> execute(QueryCompiler.Plan plan, Set<String> scope) throws Exception {
        String seed = Files.readString(Path.of("../docker/mysql/dw.sql"));
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:seed;MODE=MySQL;NON_KEYWORDS=YEAR,MONTH,DAY");
             var load = connection.createStatement()) {
            load.execute(seed.substring(seed.indexOf("DROP TABLE")));
            var compiled = QueryCompiler.compile(plan, catalog, scope);
            try (var statement = connection.prepareStatement(compiled.sql())) {
                for (int i = 0; i < compiled.parameters().size(); i++) {
                    statement.setObject(i + 1, compiled.parameters().get(i));
                }
                try (var result = statement.executeQuery()) {
                    var rows = new ArrayList<String>();
                    while (result.next()) {
                        var columns = new ArrayList<String>();
                        for (int i = 1; i <= result.getMetaData().getColumnCount(); i++) {
                            columns.add(result.getString(i));
                        }
                        rows.add(String.join("|", columns));
                    }
                    return rows;
                }
            }
        }
    }
}
