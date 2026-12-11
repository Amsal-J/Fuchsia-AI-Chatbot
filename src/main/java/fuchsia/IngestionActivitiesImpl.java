package fuchsia;

import io.temporal.activity.Activity;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.temporal.failure.ApplicationFailure;
import java.net.URLConnection;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;
import javax.sql.DataSource;

public class IngestionActivitiesImpl implements IngestionActivities {

    private static final Logger log = LoggerFactory.getLogger(IngestionActivitiesImpl.class);

    private final DataSource dataSource;

    static final String UNKNOWN_TYPE = "application/octet-stream";

    public IngestionActivitiesImpl(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    private Set<String> alreadyStored(List<String> names) throws SQLException {
        Set<String> found = new HashSet<>();
        if (names.isEmpty()) {
            return found;
        }

        String sql = "SELECT filename FROM documents WHERE filename = ANY(?)";
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setArray(1, connection.createArrayOf("text", names.toArray()));

            try (ResultSet results = statement.executeQuery()) {
                while (results.next()) {
                    found.add(results.getString("filename"));
                }
            }
        }
        return found;
    }

    @Override
    public List<String> findNewFiles(String sourceDir) {
        Path source = Paths.get(sourceDir);

        try (Stream<Path> files = Files.list(source)) {
            List<String> names = files
                    .filter(Files::isRegularFile)
                    .map(p -> p.getFileName().toString())
                    .filter(name -> !name.startsWith("."))
                    .sorted()
                    .toList();

            Set<String> stored = alreadyStored(names);
            List<String> newFiles = names.stream()
                    .filter(name -> !stored.contains(name))
                    .toList();

            log.info("Found {} new file(s): {}", newFiles.size(), newFiles);
            return newFiles;
        } catch (IOException | SQLException e) {
            throw Activity.wrap(e);
        }
    }

    static String sha256(byte[] content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashBytes = digest.digest(content);
            return HexFormat.of().formatHex(hashBytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    static String contentTypeOf(Path file) throws IOException {
        String type = Files.probeContentType(file);
        if (type == null) {
            type = URLConnection.guessContentTypeFromName(file.getFileName().toString());
        }
        if (type == null) {
            type = UNKNOWN_TYPE;
        }
        return type;
    }

    @Override
    public void storeFile(String sourceDir, String fileName) {
        Path file = Paths.get(sourceDir, fileName);

        if (!Files.exists(file)) {
            log.info("Skipping {} (no longer in {})", fileName, sourceDir);
            return;
        }

        try {
            byte[] content = Files.readAllBytes(file);

            if (content.length == 0) {
                throw ApplicationFailure.newNonRetryableFailure(fileName + " is empty", "EmptyFile");
            }

            String sql = "INSERT INTO documents (filename, content, size_bytes, sha256, content_type) "
                        + "VALUES (?, ?, ?, ?, ?) ON CONFLICT (filename) DO NOTHING";

            try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {

                statement.setString(1, fileName);
                statement.setBytes(2, content);
                statement.setLong(3, content.length);
                statement.setString(4, sha256(content));
                statement.setString(5, contentTypeOf(file));

                int rows = statement.executeUpdate();

                if (rows == 1) {
                    log.info("Stored {} in the database", fileName);
                }
                else {
                    log.info("Skipping {} (already in the database)", fileName);
                }
            }

            // Deletes files from folder1 after they have been successfully been put into or found in the database.
            // To keep folder1 clean and to prevent constant entries of bad files that need to be reviewed / parser
            // needs updating and can manually be reuploaded after fixes have been implemented.
            Files.deleteIfExists(file);
            log.info("Deleted {} from the source directory ({})", fileName, sourceDir);

        } catch (IOException | SQLException e) {
            throw Activity.wrap(e);
        }
    }
}