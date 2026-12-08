package fuchsia;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.temporal.failure.ApplicationFailure;
import java.sql.SQLException;
import java.util.Random;

class IngestionActivitiesImplTest {

    @TempDir
    Path tempDir;

    private Path folder1;
    private IngestionActivitiesImpl activities;

    @BeforeEach
    void setUp() throws IOException, SQLException {
        TestDatabase.clear();
        folder1 = Files.createDirectory(tempDir.resolve("folder1"));
        activities = new IngestionActivitiesImpl(TestDatabase.dataSource());
    }

    // -------------- helpers --------------

    private void createFile(Path folder, String name, String content) throws IOException {
        Files.writeString(folder.resolve(name), content);
    }

    private List<String> findNew() {
        return activities.findNewFiles(folder1.toString());
    }

    // -------------- findNewFiles --------------

    @Test
    void findNewFiles_returnsEmptyList_whenFolder1IsEmpty() {
        assertTrue(findNew().isEmpty());
    }

    @Test
    void findNewFiles_returnsFilesThatAreOnlyInFolder1() throws IOException {
        createFile(folder1, "a.txt", "A");
        createFile(folder1, "b.txt", "B");

        assertEquals(List.of("a.txt", "b.txt"), findNew());
    }

    @Test
    void findNewFiles_skipsFilesAlreadyInTheDatabase() throws IOException, SQLException {
        createFile(folder1, "a.txt", "A");
        createFile(folder1, "b.txt", "B");
        activities.storeFile(folder1.toString(), "a.txt");

        assertEquals(List.of("b.txt"), findNew());
    }

    @Test
    void findNewFiles_skipsHiddenFiles() throws IOException {
        createFile(folder1, ".DS_Score", "junk");
        createFile(folder1, "visible.txt", "hi");

        assertEquals(List.of("visible.txt"), findNew());
    }

    @Test
    void findNewFiles_skipsSubfolders() throws IOException {
        Files.createDirectory(folder1.resolve("subfolder"));
        createFile(folder1, "file.txt", "hi");

        assertEquals(List.of("file.txt"), findNew());
    }

    @Test
    void findNewFiles_returnsNamesInAlphabeticalOrder() throws IOException {
        createFile(folder1, "c.txt", "C");
        createFile(folder1, "a.txt", "A");
        createFile(folder1, "b.txt", "B");

        assertEquals(List.of("a.txt", "b.txt", "c.txt"), findNew());
    }

    @Test
    void findNewFiles_throws_whenFolder1DoesNotExist() {
        String missing = tempDir.resolve("does-not-exist").toString();

        assertThrows(RuntimeException.class, () -> activities.findNewFiles(missing));
    }

    // -------------- storeFile --------------

    /** sha256 of the text "hello" */
    private static final String HELLO_SHA256 = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824";

    /**
     * filename, content, size_bytes, sha256, content_type, scan_status for every
     * stored row.
     */
    private List<List<Object>> storedRows() throws SQLException {
        return TestDatabase.query("SELECT filename, content, size_bytes, sha256, content_type, scan_status "
                + "FROM documents ORDER BY filename");
    }

    @Test
    void storeFile_savesTheFileAndItsDetails_andRemovesItFromFolder1() throws IOException, SQLException {
        createFile(folder1, "a.txt", "hello");

        activities.storeFile(folder1.toString(), "a.txt");

        List<List<Object>> rows = storedRows();
        assertEquals(1, rows.size());
        List<Object> row = rows.get(0);
        assertEquals("a.txt", row.get(0));
        assertArrayEquals("hello".getBytes(), (byte[]) row.get(1));
        assertEquals(5L, row.get(2));
        assertEquals(HELLO_SHA256, row.get(3));
        assertEquals("text/plain", row.get(4));
        assertEquals("unscanned", row.get(5));
        assertFalse(Files.exists(folder1.resolve("a.txt")), "file should be removed from folder1 once stored");
    }

    @Test
    void storeFile_keepsBinaryFilesByteForByte() throws IOException, SQLException {
        byte[] content = new byte[50_000];
        new Random(42).nextBytes(content);
        Files.write(folder1.resolve("photo.bin"), content);

        activities.storeFile(folder1.toString(), "photo.bin");

        assertArrayEquals(content, (byte[]) storedRows().get(0).get(1));
    }

    @Test
    void storeFile_twice_keepsOneRowWithTheFirstVersion_andStillRemovesTheFile() throws IOException, SQLException {
        createFile(folder1, "a.txt", "first");
        activities.storeFile(folder1.toString(), "a.txt");

        createFile(folder1, "a.txt", "second"); // same name, different content
        activities.storeFile(folder1.toString(), "a.txt"); // e.g. a Temporal retry

        List<List<Object>> rows = storedRows();
        assertEquals(1, rows.size());
        assertArrayEquals("first".getBytes(), (byte[]) rows.get(0).get(1));
        assertFalse(Files.exists(folder1.resolve("a.txt")), "a retry should still clean up folder1");
    }

    @Test
    void storeFile_onlyRemovesTheFileItStored() throws IOException {
        createFile(folder1, "a.txt", "A");
        createFile(folder1, "b.txt", "B");

        activities.storeFile(folder1.toString(), "a.txt");

        assertFalse(Files.exists(folder1.resolve("a.txt")));
        assertTrue(Files.exists(folder1.resolve("b.txt")), "other files must be left alone");
    }

    @Test
    void storeFile_skipsQuietly_whenTheFileIsMissing() throws SQLException {
        assertDoesNotThrow(() -> activities.storeFile(folder1.toString(), "ghost.txt"));
        assertTrue(storedRows().isEmpty());
    }

    @Test
    void storeFile_rejectsEmptyFiles_withoutRetries() throws IOException, SQLException {
        createFile(folder1, "empty.txt", "");

        ApplicationFailure failure = assertThrows(ApplicationFailure.class,
                () -> activities.storeFile(folder1.toString(), "empty.txt"));

        assertTrue(failure.isNonRetryable());
        assertTrue(storedRows().isEmpty());
        assertTrue(Files.exists(folder1.resolve("empty.txt")), "a rejected file is not deleted");
    }

    // -------------- sha256 and contentTypeOf --------------

    @Test
    void sha256_matchesTheKnownValue() {
        assertEquals(HELLO_SHA256, IngestionActivitiesImpl.sha256("hello".getBytes()));
    }

    @Test
    void contentTypeOf_recognisesCommonTypes() throws IOException {
        createFile(folder1, "notes.txt", "x");
        createFile(folder1, "report.pdf", "x");

        assertEquals("text/plain", IngestionActivitiesImpl.contentTypeOf(folder1.resolve("notes.txt")));
        assertEquals("application/pdf", IngestionActivitiesImpl.contentTypeOf(folder1.resolve("report.pdf")));
    }

    @Test
    void contentTypeOf_unknownType_fallsBackToOctetStream() throws IOException {
        createFile(folder1, "data.zzz-unknown", "x");

        assertEquals(IngestionActivitiesImpl.UNKNOWN_TYPE,
                IngestionActivitiesImpl.contentTypeOf(folder1.resolve("data.zzz-unknown")));
    }
}