package fuchsia;

import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.postgresql.ds.PGSimpleDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Database {

    private static final Logger log = LoggerFactory.getLogger(Database.class);

    // Connection details from the environment (.env via Docker Compose).
    public static DataSource fromEnvironment() {
        String host = env("DB_HOST", "localhost");
        String port = env("DB_PORT", "5432");
        String dbName = required("POSTGRES_DB");
        String user = required("POSTGRES_USER");
        String password = required("POSTGRES_PASSWORD");

        String url = "jdbc:postgresql://" + host + ":" + port + "/" + dbName;
        return dataSource(url, user, password);
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        return value;
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " is not set. Copy .env.example to .env and fill it in");
        }
        return value;
    }

    // A connection to any Postgres (tests will use this with their own details).
    public static DataSource dataSource(String url, String user, String password) {
        PGSimpleDataSource source = new PGSimpleDataSource();
        source.setURL(url);
        source.setUser(user);
        source.setPassword(password);

        return source;
    }

    // Runs any db/migration files not yet applied to this database.
    public static void migrate(DataSource dataSource) {
        MigrateResult result = Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .load()
                .migrate();

        log.info("Database tables up to date ({} new migration(s) applied)", result.migrationsExecuted);
    }

    private Database() {}
}