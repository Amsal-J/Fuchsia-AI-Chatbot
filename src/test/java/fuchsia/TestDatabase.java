package fuchsia;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * One throwaway PostgreSQL shared by every test class: the same image as Docker Compose,
 * started on first use, tables created by the real Flyway migrations (V1, V2...), and removed
 * automatically when the tests finish. Docker must be running.
 */
final class TestDatabase {

    private static final String IMAGE = "pgvector/pgvector:0.8.7-pg18-bookworm";

    private static DataSource dataSource;

    /** The shared database, started and migrated the first time it's asked for. */
    @SuppressWarnings("resource")
    static synchronized DataSource dataSource() {
        if (dataSource == null) {
            PostgreSQLContainer postgres = new PostgreSQLContainer(IMAGE);
            postgres.start();
            dataSource = Database.dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
            Database.migrate(dataSource);
        }
        return dataSource;
    }

    /** Empties every table so every test starts clean. */
    static void clear() throws SQLException {
        update("TRUNCATE qa_entries, documents, qa_embeddings, embedding_usage, answer_usage");
    }

    /** Runs a statement that returns no rows (INSERT, UPDATE, DELETE...). Returns how many rows it changed. */
    static int update(String sql, Object... params) throws SQLException {
        try (Connection connection = dataSource().getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            fill(statement, params);
            return statement.executeUpdate();
        }
    }

    /** Runs a query. Each row comes back as a list of its column values, in SELECT order. */
    static List<List<Object>> query(String sql, Object... params) throws SQLException {
        try (Connection connection = dataSource().getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            fill(statement, params);
            try (ResultSet results = statement.executeQuery()) {
                int columns = results.getMetaData().getColumnCount();
                List<List<Object>> rows = new ArrayList<>();
                while (results.next()) {
                    List<Object> row = new ArrayList<>();
                    for (int i = 1; i <= columns; i++) {
                        row.add(results.getObject(i));
                    }
                    rows.add(row);
                }
                return rows;
            }
        }
    }

    /** Fills the ?s in order. */
    private static void fill(PreparedStatement statement, Object... params) throws SQLException {
        for (int i = 0; i < params.length; i++) {
            statement.setObject(i + 1, params[i]);
        }
    }

    private TestDatabase() {}
}