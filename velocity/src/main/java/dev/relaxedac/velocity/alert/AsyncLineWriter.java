package dev.relaxedac.velocity.alert;

import dev.relaxedac.velocity.util.RateLimitedLog;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Append-only text log that never blocks the caller: lines are queued and written by
 * {@link #flush()}, which runs on a scheduler thread (and synchronously on shutdown).
 * Rotates to {@code <name>.1} past {@link #MAX_BYTES}.
 */
public final class AsyncLineWriter {
    private static final int MAX_QUEUED = 50_000;
    private static final long MAX_BYTES = 20L * 1024 * 1024;

    private final Path file;
    private final RateLimitedLog warn;
    private final ConcurrentLinkedQueue<String> queue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger queued = new AtomicInteger();
    private final AtomicLong dropped = new AtomicLong();

    public AsyncLineWriter(Path file, RateLimitedLog warn) {
        this.file = file;
        this.warn = warn;
    }

    public void append(String line) {
        if (queued.incrementAndGet() > MAX_QUEUED) {
            queued.decrementAndGet();
            dropped.incrementAndGet();
            return;
        }
        queue.add(line);
    }

    public synchronized void flush() {
        if (queue.isEmpty()) return;
        try {
            rotateIfNeeded();
            try (BufferedWriter w = Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE)) {
                long lost = dropped.getAndSet(0);
                if (lost > 0) {
                    w.write("... " + lost + " alert lines dropped (writer queue full)");
                    w.newLine();
                }
                String line;
                while ((line = queue.poll()) != null) {
                    queued.decrementAndGet();
                    w.write(line);
                    w.newLine();
                }
            }
        } catch (IOException e) {
            warn.warn("alertlog", "Could not write " + file.getFileName() + ": " + e);
        }
    }

    private void rotateIfNeeded() throws IOException {
        if (Files.exists(file) && Files.size(file) > MAX_BYTES) {
            Files.move(file, file.resolveSibling(file.getFileName() + ".1"), StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
