package shopkeeper.platform;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
final class Warehouse {
    private final String url;
    private final String username;
    private final String password;

    Warehouse(Environment environment) {
        url = environment.getProperty("SHOP_DW_JDBC_URL",
            "jdbc:mysql://127.0.0.1:3306/dw?connectTimeout=5000&socketTimeout=20000");
        username = environment.getProperty("SHOP_DW_USERNAME", "shop_readonly");
        password = environment.getProperty("SHOP_DW_PASSWORD");
    }

    List<Map<String, Object>> execute(QueryCompiler.Statement query, QueryJob job)
        throws SQLException {
        if (password == null || password.isBlank()) {
            throw new SQLException("Read-only warehouse credentials are missing");
        }
        try (var connection = DriverManager.getConnection(url, username, password)) {
            connection.setReadOnly(true);
            try (var statement = connection.prepareStatement(query.sql())) {
                statement.setQueryTimeout(15);
                statement.setMaxRows(query.limit());
                for (int i = 0; i < query.parameters().size(); i++) {
                    statement.setObject(i + 1, query.parameters().get(i));
                }
                if (!job.attach(statement)) {
                    return List.of();
                }
                try (var result = statement.executeQuery()) {
                    var rows = new ArrayList<Map<String, Object>>();
                    var columns = result.getMetaData();
                    while (result.next()) {
                        var row = new LinkedHashMap<String, Object>();
                        for (int i = 1; i <= columns.getColumnCount(); i++) {
                            row.put(columns.getColumnLabel(i), result.getObject(i));
                        }
                        rows.add(row);
                    }
                    return rows;
                } finally {
                    job.detach(statement);
                }
            }
        }
    }
}
