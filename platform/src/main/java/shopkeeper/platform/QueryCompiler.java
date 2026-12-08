package shopkeeper.platform;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class QueryCompiler {
    record Plan(String dataset, List<String> metrics, List<String> dimensions,
                List<Filter> filters, List<Sort> order_by, Integer limit) {}
    record Filter(String field, String op, String value) {}
    record Sort(String field, String direction) {}
    record Statement(String sql, List<Object> parameters, int limit) {}

    private static final Map<String, String> METRICS = Map.of(
        "gmv", "SUM(CAST(o.order_amount AS DECIMAL(18,2)))",
        "aov", "ROUND(AVG(CAST(o.order_amount AS DECIMAL(18,2))), 2)",
        "units_sold", "SUM(o.order_quantity)", "order_count", "COUNT(*)"
    );
    private static final Map<String, String> DIMENSIONS = Map.of(
        "region", "r.region_name", "category", "p.category", "product", "p.product_name",
        "member_level", "c.member_level", "order_date", "o.date_id"
    );

    static Statement compile(Plan plan, JsonNode catalog, Set<String> regions) {
        require(plan != null && catalog.path("id").asText().equals(plan.dataset()),
            "请选择可用的数据集。");
        require(regions != null && !regions.isEmpty(), "当前用户没有可查询的地区。");
        require(plan.metrics() != null && !plan.metrics().isEmpty() && plan.metrics().size() <= 4
            && plan.dimensions() != null && plan.dimensions().size() <= 5
            && plan.filters() != null && plan.filters().size() <= 12
            && plan.order_by() != null && plan.order_by().size() <= 5,
            "查询指标、维度、筛选或排序超出支持范围。");
        require(plan.limit() != null && plan.limit() >= 1 && plan.limit() <= 500,
            "结果行数必须在 1 至 500 之间。");

        var outputs = new LinkedHashSet<String>();
        var select = new ArrayList<String>();
        var groups = new ArrayList<String>();
        for (String id : plan.dimensions()) {
            String column = lookup(DIMENSIONS, catalog.path("dimensions"), id);
            require(outputs.add(id), "输出维度重复。");
            select.add(column + " AS " + alias(id));
            groups.add(column);
            if ("product".equals(id)) {
                groups.add("o.product_id");
            }
        }
        for (String id : plan.metrics()) {
            String metric = lookup(METRICS, catalog.path("metrics"), id);
            require(outputs.add(id), "输出指标重复。");
            select.add(metric + " AS " + alias(id));
        }

        var parameters = new ArrayList<Object>();
        var conditions = new ArrayList<String>();
        conditions.add("r.region_name IN (" + String.join(", ", regions.stream().map(r -> "?").toList()) + ")");
        parameters.addAll(regions);
        for (Filter filter : plan.filters()) {
            require(filter != null, "筛选条件不能为空。");
            String column = lookup(DIMENSIONS, catalog.path("dimensions"), filter.field());
            JsonNode dimension = catalog.path("dimensions").path(filter.field());
            require(contains(dimension.path("operators"), filter.op()), "筛选操作不受支持。");
            if ("order_date".equals(filter.field())) {
                parameters.add(dateId(filter.value()));
            } else {
                require(contains(dimension.path("values"), filter.value()),
                    "筛选值未知或超出授权范围，请确认筛选条件。");
                parameters.add(filter.value());
            }
            String operator = switch (filter.op()) {
                case "gte" -> ">=";
                case "lt" -> "<";
                default -> "=";
            };
            conditions.add(column + " " + operator + " ?");
        }

        var order = new ArrayList<String>();
        var sorted = new LinkedHashSet<String>();
        for (Sort sort : plan.order_by()) {
            require(sort != null && outputs.contains(sort.field()) && sorted.add(sort.field())
                && ("asc".equals(sort.direction()) || "desc".equals(sort.direction())),
                "排序字段必须是唯一的输出字段，排序方向须为升序或降序。");
            order.add(alias(sort.field()) + ("desc".equals(sort.direction()) ? " DESC" : " ASC"));
        }
        for (String id : plan.dimensions()) {
            if (sorted.add(id)) {
                order.add(alias(id) + " ASC");
            }
        }
        if (plan.dimensions().contains("product")) {
            order.add("o.product_id ASC");
        }

        String sql = "SELECT " + String.join(", ", select)
            + " FROM fact_order o JOIN dim_region r ON r.region_id = o.region_id"
            + " LEFT JOIN dim_product p ON p.product_id = o.product_id"
            + " LEFT JOIN dim_customer c ON c.customer_id = o.customer_id"
            + " WHERE " + String.join(" AND ", conditions)
            + (groups.isEmpty() ? "" : " GROUP BY " + String.join(", ", groups))
            + (order.isEmpty() ? "" : " ORDER BY " + String.join(", ", order))
            + " LIMIT ?";
        parameters.add(plan.limit());
        return new Statement(sql, List.copyOf(parameters), plan.limit());
    }

    static boolean contains(JsonNode array, String value) {
        for (JsonNode node : array) {
            if (node.asText().equals(value)) {
                return true;
            }
        }
        return false;
    }

    private static int dateId(String value) {
        require(value != null && value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"),
            "日期必须为 YYYY-MM-DD。");
        try {
            return Integer.parseInt(LocalDate.parse(value).format(DateTimeFormatter.BASIC_ISO_DATE));
        } catch (DateTimeParseException exception) {
            throw new IllegalArgumentException("日期无效。");
        }
    }

    private static String lookup(Map<String, String> names, JsonNode catalog, String id) {
        require(id != null && names.containsKey(id) && catalog.has(id), "查询使用了未知的指标或维度。");
        return names.get(id);
    }

    private static String alias(String validatedId) {
        return "`" + validatedId + "`";
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }
}
