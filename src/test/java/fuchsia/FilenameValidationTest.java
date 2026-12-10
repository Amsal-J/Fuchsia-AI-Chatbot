package fuchsia;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import java.time.Instant;
import org.junit.jupiter.params.provider.CsvSource;

class FilenameValidationTest {

    // ---------- allowed ----------

    @ParameterizedTest
    @ValueSource(strings = {
            "report.pdf",
            "my file.txt",
            "report.v2.final.pdf",
            "résumé.pdf",
            "a",
            "UPPER.TXT",
            "no-extension"
    })
    void acceptsNormalFilenames(String name) {
        assertNull(FileIngestionServiceImpl.validateFilename(name));
    }

    @Test
    void acceptsNameAtTheLimit() {
        assertNull(FileIngestionServiceImpl.validateFilename("a".repeat(FileIngestionServiceImpl.MAX_FILENAME_LENGTH)));
    }

    @Test
    void limitLeavesRoomForTheTimestampTag() {
        // The longest allowed name must still fit the 255-character filesystem limit
        // once tagged.
        String longest = "a".repeat(FileIngestionServiceImpl.MAX_FILENAME_LENGTH);
        assertEquals(255, FileIngestionServiceImpl.withTimestamp(longest, Instant.EPOCH).length());
    }

    // ---------- rejected ----------

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { "   ", "\t" })
    void rejectsMissingFilenames(String name) {
        assertEquals("Filename is required", FileIngestionServiceImpl.validateFilename(name));
    }

    @Test
    void rejectsNameOneOverTheLimit() {
        String problem = FileIngestionServiceImpl
                .validateFilename("a".repeat(FileIngestionServiceImpl.MAX_FILENAME_LENGTH + 1));
        assertNotNull(problem);
        assertTrue(problem.contains("too long"), problem);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "a/b.txt",
            "a\\b.txt",
            "../evil.txt",
            "..\\evil.txt",
            "/etc/passwd",
            "folder/"
    })
    void rejectsPathSeparators(String name) {
        assertEquals("Filename must not contain path separators",
                FileIngestionServiceImpl.validateFilename(name));
    }

    @ParameterizedTest
    @ValueSource(strings = { ".secret", ".", "..", ".DS_Store" })
    void rejectsLeadingDot(String name) {
        assertEquals("Filenames starting with '.' are not allowed",
                FileIngestionServiceImpl.validateFilename(name));
    }

    // ---------- timestamp tag ----------

    private static final Instant AT = Instant.parse("2026-12-07T21:40:12.345Z");

    @ParameterizedTest
    @CsvSource({
            "report.pdf,          report_20261207T214012345.pdf",
            "no-extension,        no-extension_20261207T214012345",
            "report.v2.final.pdf, report.v2.final_20261207T214012345.pdf",
            "archive.tar.gz,      archive.tar_20261207T214012345.gz",
            "my file.txt,         my file_20261207T214012345.txt",
            "résumé.pdf,          résumé_20261207T214012345.pdf"
    })
    void tagGoesBeforeTheLastExtension(String original, String expected) {
        assertEquals(expected, FileIngestionServiceImpl.withTimestamp(original, AT));
    }

    @Test
    void tagIsInUtc() {
        // 11:30 PM in Toronto on Dec 7 is already Dec 8 in UTC.
        Instant lateEvening = Instant.parse("2026-12-08T04:30:00Z");
        assertEquals("a_20261208T043000000.txt", FileIngestionServiceImpl.withTimestamp("a.txt", lateEvening));
    }

    @Test
    void tagHasMillisecondsSoQuickReuploadsDiffer() {
        assertNotEquals(
                FileIngestionServiceImpl.withTimestamp("a.txt", AT),
                FileIngestionServiceImpl.withTimestamp("a.txt", AT.plusMillis(1)));
    }
}