package fuchsia;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.google.protobuf.ByteString;
import fuchsia.grpc.FileIngestionServiceGrpc;
import fuchsia.grpc.UploadFileRequest;
import fuchsia.grpc.UploadFileResponse;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.util.stream.Stream;

class FileIngestionServerTest {

    @TempDir
    Path folder1;

    private final List<Server> servers = new ArrayList<>();
    private final List<ManagedChannel> channels = new ArrayList<>();

    @AfterEach
    void tearDown() throws InterruptedException {
        for (ManagedChannel channel : channels) {
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
        for (Server server : servers) {
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    // ---------- helpers ----------

    private Server startServer(int port, Path dir) throws IOException {
        Server server = FileIngestionServer.start(port, dir);
        servers.add(server); // remembered so @AfterEach always cleans it up
        return server;
    }

    private FileIngestionServiceGrpc.FileIngestionServiceBlockingStub connect(int port) {
        ManagedChannel channel = ManagedChannelBuilder.forAddress("localhost", port)
                .usePlaintext()
                .build();
        channels.add(channel);
        return FileIngestionServiceGrpc.newBlockingStub(channel)
                .withDeadlineAfter(10, TimeUnit.SECONDS);
    }

    private static UploadFileRequest request(String filename, byte[] content) {
        return UploadFileRequest.newBuilder()
                .setFilename(filename)
                .setContent(ByteString.copyFrom(content))
                .build();
    }

    /**
     * The real server tags names with the current time, so find the one file
     * instead of guessing its name.
     */
    private static Path onlyFileIn(Path dir) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            List<Path> all = files.toList();
            assertEquals(1, all.size(), "expected exactly one file in " + dir + ": " + all);
            return all.get(0);
        }
    }

    private static boolean isEmpty(Path dir) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.findAny().isEmpty();
        }
    }

    // ---------- starting ----------

    @Test
    void startsOnRandomPort_andAcceptsUploadsOverTheNetwork() throws IOException {
        Server server = startServer(0, folder1);
        assertTrue(server.getPort() > 0, "the OS should have assigned a real port");

        UploadFileResponse response = connect(server.getPort())
                .uploadFile(request("hello.txt", "hi".getBytes(UTF_8)));

        assertTrue(response.getAccepted());
        assertEquals("hi", Files.readString(onlyFileIn(folder1)));
    }

    @Test
    void createsTargetFolderIfMissing() throws IOException {
        Path newDir = folder1.resolve("created-on-start");

        startServer(0, newDir);

        assertTrue(Files.isDirectory(newDir));
    }

    @Test
    void startingOnAPortAlreadyInUse_fails() throws IOException {
        Server first = startServer(0, folder1);

        assertThrows(IOException.class, () -> startServer(first.getPort(), folder1));
    }

    // ---------- stopping ----------

    @Test
    void shutdown_terminatesServer_andReleasesPort() throws Exception {
        Server server = startServer(0, folder1);
        int port = server.getPort();

        server.shutdown();
        assertTrue(server.awaitTermination(5, TimeUnit.SECONDS), "server should stop within 5s");
        assertTrue(server.isTerminated());

        Server again = startServer(port, folder1); // the same port is free again
        assertEquals(port, again.getPort());
    }

    @Test
    void afterShutdown_clientsGetUnavailable() throws Exception {
        Server server = startServer(0, folder1);
        int port = server.getPort();
        server.shutdown().awaitTermination(5, TimeUnit.SECONDS);

        StatusRuntimeException e = assertThrows(StatusRuntimeException.class,
                () -> connect(port).uploadFile(request("a.txt", "x".getBytes(UTF_8))));

        assertEquals(Status.Code.UNAVAILABLE, e.getStatus().getCode());
    }

    // ---------- size limits ----------

@Test
    void fileOver4MB_isAccepted_nowThatTheLimitIsRaised() throws IOException {
        Server server = startServer(0, folder1);
        byte[] content = new byte[6 * 1024 * 1024]; // over gRPC's old default of 4 MB
        content[0] = 1; // non-empty

        UploadFileResponse response = connect(server.getPort())
                .uploadFile(request("photos.eml", content));

        assertTrue(response.getAccepted());
        assertEquals(content.length, Files.size(onlyFileIn(folder1)));
    }

    @Test
    void fileAtTheMaxSize_isAccepted() throws IOException {
        Server server = startServer(0, folder1);
        byte[] content = new byte[(int) FileIngestionClient.MAX_FILE_BYTES];
        content[0] = 1; // non-empty

        UploadFileResponse response = connect(server.getPort())
                .uploadFile(request("big.bin", content));

        assertTrue(response.getAccepted());
        assertEquals(content.length, Files.size(onlyFileIn(folder1)));
    }

    @Test
    void messageOverTheLimit_isRejected_andNothingIsWritten() throws IOException {
        Server server = startServer(0, folder1);
        byte[] content = new byte[FileIngestionServer.MAX_MESSAGE_BYTES + 1];

        StatusRuntimeException e = assertThrows(StatusRuntimeException.class,
                () -> connect(server.getPort()).uploadFile(request("too-big.bin", content)));

        // The server rejects with RESOURCE_EXHAUSTED, but because it cuts off the
        // client mid-upload, the client may only see CANCELLED. Either means rejected.
        Status.Code code = e.getStatus().getCode();
        assertTrue(code == Status.Code.RESOURCE_EXHAUSTED || code == Status.Code.CANCELLED,
                "expected RESOURCE_EXHAUSTED or CANCELLED but was " + code);
        assertTrue(isEmpty(folder1), "nothing should be written");
    }
}