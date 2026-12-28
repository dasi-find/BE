package com.dasifind.backend.domain.policeitem.importer;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Component
class PoliceItemImportRunner implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(PoliceItemImportRunner.class);
    private static final String OPTION = "refind.police-items-file";
    private static final String WATCH = "refind.watch-police-items";
    private final PoliceItemImporter importer;
    private ScheduledExecutorService watcher;
    private Path watched;
    private Snapshot lastApplied;

    private record Snapshot(Object fileKey, FileTime modified, long bytes) {}

    PoliceItemImportRunner(PoliceItemImporter importer) {
        this.importer = importer;
    }

    @Override
    public void run(ApplicationArguments args) {
        var paths = args.getOptionValues(OPTION);
        boolean watch = args.containsOption(WATCH);
        if (paths == null && !watch) return;
        if (paths == null || paths.size() != 1 || paths.getFirst().isBlank()) {
            throw new IllegalArgumentException("Supply one local file using --" + OPTION);
        }
        var file = Path.of(paths.getFirst());
        if (!watch) {
            load(file);
            return;
        }
        if (!args.getOptionValues(WATCH).isEmpty()) {
            throw new IllegalArgumentException("Use --" + WATCH + " without a value");
        }
        watched = file;
        refresh();
        // A large snapshot must not block Spring's card expiration and cleanup tasks.
        watcher = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("police-item-refresh").daemon().factory());
        watcher.scheduleWithFixedDelay(this::refresh, 1, 1, TimeUnit.MINUTES);
    }

    synchronized void refresh() {
        try {
            // DATA publishes by atomic rename. Remember the pre-read identity only after commit.
            var attributes = Files.readAttributes(watched, BasicFileAttributes.class);
            var snapshot = new Snapshot(attributes.fileKey(), attributes.lastModifiedTime(), attributes.size());
            if (snapshot.equals(lastApplied)) return;
            load(watched);
            lastApplied = snapshot;
        } catch (NoSuchFileException absent) {
            // The collector can start after BE. Do not erase the previously imported rows.
        } catch (IOException | RuntimeException failure) {
            log.warn("Police item refresh failed ({}), will retry", failure.getClass().getSimpleName());
        }
    }

    @PreDestroy
    void close() {
        if (watcher != null) watcher.shutdownNow();
    }

    private void load(Path file) {
        var result = importer.importFile(file);
        log.info("Police item import complete: inserted={}, updated={}, unchanged={}",
                result.inserted(), result.updated(), result.unchanged());
    }
}
