package fuchsia;

import io.grpc.Server;
import io.grpc.ServerBuilder;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class FileIngestionServer {

    private static final Logger log = LoggerFactory.getLogger(FileIngestionServer.class);

    public static void main(String[] args) throws IOException, InterruptedException {
        Server server = start(Shared.GRPC_PORT, Paths.get(Shared.SOURCE_DIR), Database.fromEnvironment());

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("Shutting down gRPC server");
            server.shutdown();
        }));

        server.awaitTermination();
    }

    /**
     * Creates the target folder if needed and starts the server.
     * Pass port 0 to let the operating system pick any free port.
     */
    static Server start(int port, Path targetDir) throws IOException {
        return start(port, targetDir, null);
    }

    /**
     * Same, plus the review tab's ReviewService when a database is given.
     * The gRPC server is the only service the web server talks to, so it's the one that
     * holds the database credentials; the web server never sees them.
     */
    static Server start(int port, Path targetDir, DataSource dataSource) throws IOException {
        Files.createDirectories(targetDir);

        ServerBuilder<?> builder = ServerBuilder.forPort(port)
                .addService(new FileIngestionServiceImpl(targetDir));
        if (dataSource != null) {
            builder.addService(new ReviewServiceImpl(dataSource));
        }
        Server server = builder.build().start();

        log.info("gRPC server listening on port {}, saving files to {}",
                server.getPort(), targetDir.toAbsolutePath());
        return server;
    }
}