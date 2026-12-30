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
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Component
class PoliceItemImportRunner implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(PoliceItemImportRunner.class);
    private static final String OPTION = "refind.police-items-file";
    private static final String WATCH = "refind.watch-police-items";
    private static final String SELECTION = "refind.photo-selection-file";
    private final PoliceItemImporter importer;
    private final PhotoSelection photos;
    private ScheduledExecutorService watcher;
    private Path watched;
    private Path selection;
    private Set<FoundItemRow.Key> photoKeys = Set.of();
    private Snapshot lastApplied;

    private record Snapshot(Object fileKey, FileTime modified, long bytes) {}

    PoliceItemImportRunner(PoliceItemImporter importer, PhotoSelection photos) {
        this.importer = importer;
        this.photos = photos;
    }

    @Override
    public void run(ApplicationArguments args) throws IOException {
        var paths = args.getOptionValues(OPTION);
        boolean watch = args.containsOption(WATCH);
        var output = args.getOptionValues(SELECTION);
        if (output != null && !watch) {
            throw new IllegalArgumentException("Photo selection requires --" + WATCH);
        }
        if (paths == null && !watch) return;
        if (paths == null || paths.size() != 1 || paths.getFirst().isBlank()) {
            throw new IllegalArgumentException("Supply one local file using --" + OPTION);
        }
        var file = Path.of(paths.getFirst());
        if (!watch) {
            report(importer.importFile(file));
            return;
        }
        if (!args.getOptionValues(WATCH).isEmpty()) {
            throw new IllegalArgumentException("Use --" + WATCH + " without a value");
        }
        selection = output == null ? null : photos.destination(file, output);
        watched = file;
        lastApplied = null;
        refresh();
        // A large snapshot must not block Spring's card expiration and cleanup tasks.
        watcher = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("police-item-refresh").daemon().factory());
        watcher.scheduleWithFixedDelay(this::refresh, 1, 1, TimeUnit.MINUTES);
    }

    synchronized void refresh() {
        try {
            // DATA publishes by atomic rename. Remember the pre-read identity only after commit.
            var snapshot = snapshot();
            if (!snapshot.equals(lastApplied)) {
                var result = importer.importSnapshot(watched, selection != null);
                photoKeys = result.photoKeys();
                lastApplied = snapshot;
                report(result.counts());
            }
            // Cards, feedback and asynchronous rankings can change without a new DATA file.
            if (selection != null) publishSelection();
        } catch (NoSuchFileException absent) {
            // The collector can start after BE. Do not erase the previously imported rows.
        } catch (IOException | RuntimeException failure) {
            log.warn("Police item refresh failed ({}), will retry", failure.getClass().getSimpleName());
        }
    }

    private Snapshot snapshot() throws IOException {
        var attributes = Files.readAttributes(watched, BasicFileAttributes.class);
        return new Snapshot(attributes.fileKey(), attributes.lastModifiedTime(), attributes.size());
    }

    private void publishSelection() throws IOException {
        byte[] json = photos.select(photoKeys);
        photos.validateOutput(selection);
        var temp = Files.createTempFile(selection.getParent(), ".photo-selection-", ".tmp");
        try {
            Files.write(temp, json);
            if (lastApplied.equals(snapshot())) {
                Files.move(temp, selection, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    @PreDestroy
    void close() {
        if (watcher != null) watcher.shutdownNow();
    }

    private void report(PoliceItemImporter.ImportResult result) {
        log.info("Police item import complete: inserted={}, updated={}, unchanged={}",
                result.inserted(), result.updated(), result.unchanged());
    }
}
