package io.github.yitingzhiqi.trustscf.llmgateway;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayDeque;
import java.util.Deque;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Usage rows waiting for MySQL, one JSON object per line in numbered segment files.
 *
 * <p>Any thread may append. Only the usage writer reads, oldest segment first. A segment is deleted once all its
 * rows are done, so a crash replays part of a segment again; the row's primary key makes that harmless.
 */
final class UsageSpool implements AutoCloseable {

    enum Append { STORED, FULL, FAILED }

    /** The oldest line; {@code row} is null when the line cannot be read back. */
    record Entry(UsageRecord row) {
    }

    private record Segment(Path path, long bytes, long rows) {
    }

    private static final Logger log = LoggerFactory.getLogger(UsageSpool.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String SEGMENT = "usage-[0-9]{19}\\.ndjson";

    private final Path directory;
    private final long maxBytes;
    private final FileChannel lock;
    private final Deque<Segment> sealed = new ArrayDeque<>();
    private long sequence;
    private long bytes;
    private long rows;
    private boolean closed;

    private Path activePath;
    private long activeRows;
    private long activeBytes;
    // Not a FileChannel: an interrupt on the calling thread would close that.
    private RandomAccessFile active;

    // Read position in the oldest sealed segment.
    private BufferedReader head;
    private Entry current;
    private long headDone;

    UsageSpool(Path directory, long maxBytes) {
        this.directory = directory;
        this.maxBytes = maxBytes;
        FileChannel channel = null;
        try {
            Files.createDirectories(directory);
            if (Files.getFileAttributeView(directory, PosixFileAttributeView.class) != null) {
                Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
            }
            channel = FileChannel.open(directory.resolve("lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            if (!locked(channel)) {
                throw new IllegalStateException("billing.spool.directory is used by another gateway: " + directory);
            }
            adoptSegments();
        } catch (IOException error) {
            closeQuietly(channel);
            throw new IllegalStateException("billing.spool.directory is not usable: " + directory, error);
        } catch (RuntimeException error) {
            closeQuietly(channel);
            throw error;
        }
        lock = channel;
    }

    synchronized Append append(UsageRecord row) {
        if (closed) {
            return Append.FAILED;
        }
        try {
            byte[] line = (JSON.writeValueAsString(row) + "\n").getBytes(StandardCharsets.UTF_8);
            if (bytes + line.length > maxBytes) {
                return Append.FULL;
            }
            if (active == null) {
                activePath = directory.resolve("usage-%019d.ndjson".formatted(++sequence));
                active = new RandomAccessFile(activePath.toFile(), "rw");
            }
            long start = active.getFilePointer();
            try {
                active.write(line);
            } catch (IOException error) {
                discardPartialLine(start);
                throw error;
            }
            bytes += line.length;
            activeBytes += line.length;
            activeRows++;
            rows++;
            // Small segments give space back early while a long backlog is replayed.
            if (activeBytes >= maxBytes / 16) {
                seal();
            }
            return Append.STORED;
        } catch (IOException | JacksonException error) {
            log.atWarn().addKeyValue("event", "usage_spool_failed")
                    .addKeyValue("exception", error.getClass().getSimpleName())
                    .log("LLM gateway usage spool write failed");
            return Append.FAILED;
        }
    }

    /** Returns the oldest entry without removing it, or null when nothing is waiting. */
    synchronized Entry peek() {
        if (closed) {
            return null;
        }
        try {
            while (current == null) {
                if (head == null && !openHead()) {
                    rows = 0;
                    return null;
                }
                String line = head.readLine();
                if (line == null) {
                    deleteHead();
                } else {
                    current = new Entry(parse(line));
                }
            }
            return current;
        } catch (IOException error) {
            // Reopen on the next attempt and skip the rows that are already done.
            closeQuietly(head);
            head = null;
            throw new UncheckedIOException(error);
        }
    }

    /** Marks the entry returned by {@link #peek()} as done. */
    synchronized void remove() {
        if (current != null) {
            current = null;
            headDone++;
            rows--;
            if (rows == 0) {
                try {
                    deleteHead();
                } catch (IOException ignored) {
                    // The next peek tries again.
                }
            }
        }
    }

    synchronized long rows() {
        return rows;
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        closeQuietly(head);
        closeQuietly(active);
        closeQuietly(lock);
    }

    private void adoptSegments() throws IOException {
        try (var files = Files.list(directory)) {
            for (Path file : files.filter(file -> file.getFileName().toString().matches(SEGMENT)).sorted().toList()) {
                long lines = 0;
                try (var reader = reader(file)) {
                    while (reader.readLine() != null) {
                        lines++;
                    }
                }
                sealed.add(new Segment(file, Files.size(file), lines));
                sequence = Long.parseLong(file.getFileName().toString().substring(6, 25));
                bytes += sealed.getLast().bytes();
                rows += lines;
            }
        }
    }

    private boolean openHead() throws IOException {
        if (sealed.isEmpty() && active != null) {
            seal();
        }
        if (sealed.isEmpty()) {
            return false;
        }
        try {
            head = reader(sealed.getFirst().path());
        } catch (NoSuchFileException error) {
            // Somebody cleaned the directory. Blank lines make every lost row count as unreadable.
            head = new BufferedReader(new StringReader("\n".repeat(Math.toIntExact(sealed.getFirst().rows()))));
        }
        for (long skipped = 0; skipped < headDone; skipped++) {
            head.readLine();
        }
        return true;
    }

    private void deleteHead() throws IOException {
        closeQuietly(head);
        head = null;
        Files.deleteIfExists(sealed.getFirst().path());
        bytes -= sealed.removeFirst().bytes();
        headDone = 0;
    }

    // Without this, the next row would be glued to the partial line.
    private void discardPartialLine(long start) throws IOException {
        try {
            active.setLength(start);
            active.seek(start);
        } catch (IOException error) {
            seal();
            throw error;
        }
    }

    private void seal() {
        closeQuietly(active);
        active = null;
        // The size is what was added to the total, not the file length, which can include a partial line.
        sealed.add(new Segment(activePath, activeBytes, activeRows));
        activeBytes = 0;
        activeRows = 0;
    }

    private static UsageRecord parse(String line) {
        try {
            return JSON.readValue(line, UsageRecord.class);
        } catch (JacksonException ignored) {
            // A line cut short by a crash or a full disk.
            return null;
        }
    }

    // Unlike Files.newBufferedReader, this replaces malformed bytes instead of failing the whole segment.
    private static BufferedReader reader(Path segment) throws IOException {
        return new BufferedReader(new InputStreamReader(Files.newInputStream(segment), StandardCharsets.UTF_8));
    }

    private static boolean locked(FileChannel channel) throws IOException {
        try {
            return channel.tryLock() != null;
        } catch (OverlappingFileLockException sameProcess) {
            return false;
        }
    }

    private static void closeQuietly(AutoCloseable resource) {
        if (resource == null) {
            return;
        }
        try {
            resource.close();
        } catch (Exception ignored) {
            // Every line was already handed to the operating system.
        }
    }
}
