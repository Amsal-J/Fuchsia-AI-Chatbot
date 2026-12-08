package fuchsia;

import java.time.Instant;

/** Shared upload time for tests, so the names the gRPC server saves files under are predictable. */
final class TestNames {

    /** Tests build the server with this clock: every upload happens at this moment. */
    static final Instant FIXED_TIME = Instant.parse("2026-12-07T21:40:12.345Z");

    /** The name the server gives a file uploaded at FIXED_TIME, e.g. "a.txt" -> "a_20261207T214012345.txt". */
    static String stored(String filename) {
        return FileIngestionServiceImpl.withTimestamp(filename, FIXED_TIME);
    }

    private TestNames() {}
}