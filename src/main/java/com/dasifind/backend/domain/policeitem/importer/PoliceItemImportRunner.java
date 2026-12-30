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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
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
    private static final String CUSTODY = "refind.custody-selection-file";
    private static final String ENDED = "refind.custody-ended-file";
    private final PoliceItemImporter importer;
    private final CandidateSelection candidates;
    private ScheduledExecutorService watcher;
    private Path watched;
    private Path selection;
    private Path custodySelection;
    private Path custodyEnds;
    private final Set<FoundItemRow.Key> endedKeys = new HashSet<>();
    private Set<FoundItemRow.Key> photoKeys = Set.of();
    private Snapshot lastApplied;
    private Snapshot lastEnds;

    private record Snapshot(Object fileKey, FileTime modified, long bytes) {}

    PoliceItemImportRunner(PoliceItemImporter importer, CandidateSelection candidates) {
        this.importer = importer;
        this.candidates = candidates;
    }

    @Override
    public void run(ApplicationArguments args) throws IOException {
        var paths = args.getOptionValues(OPTION);
        boolean watch = args.containsOption(WATCH);
        if (!watch && (args.containsOption(SELECTION) || args.containsOption(CUSTODY) || args.containsOption(ENDED))) {
            throw new IllegalArgumentException("Candidate file exchange requires --" + WATCH);
        }
        if (args.containsOption(CUSTODY) && !args.containsOption(ENDED)) {
            throw new IllegalArgumentException("Supply --" + ENDED + " with --" + CUSTODY);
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
        var used = new ArrayList<>(List.of(file.toAbsolutePath().normalize()));
        custodyEnds = optionalFile(args, ENDED, used);
        custodySelection = optionalFile(args, CUSTODY, used);
        selection = optionalFile(args, SELECTION, used);
        if (selection != null) candidates.prepare(selection, true);
        if (custodySelection != null) candidates.prepare(custodySelection, false);
        watched = file;
        lastApplied = null;
        lastEnds = null;
        endedKeys.clear();
        refresh();
        // A large snapshot must not block Spring's card expiration and cleanup tasks.
        watcher = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("police-item-refresh").daemon().factory());
        watcher.scheduleWithFixedDelay(this::refresh, 1, 1, TimeUnit.MINUTES);
    }

    private static Path optionalFile(ApplicationArguments args, String option, List<Path> used) throws IOException {
        var paths = args.getOptionValues(option);
        if (paths == null) return null;
        if (paths.size() != 1 || paths.getFirst().isBlank()) {
            throw new IllegalArgumentException("Supply one file with --" + option);
        }
        var path = Path.of(paths.getFirst()).toAbsolutePath().normalize();
        if (!path.toString().endsWith(".json") || Files.isSymbolicLink(path)) {
            throw new IllegalArgumentException("Expected a local JSON file");
        }
        for (var other : used) {
            if (path.equals(other) || (Files.exists(path) && Files.exists(other) && Files.isSameFile(path, other))) {
                throw new IllegalArgumentException("Use separate input, selection and custody files");
            }
        }
        used.add(path);
        return path;
    }

    synchronized void refresh() {
        // Apply confirmations first, even if the listing failed or no longer contains this item.
        if (custodyEnds != null) refreshEnds();
        try {
            // DATA publishes by atomic rename. Remember the pre-read identity only after commit.
            var snapshot = snapshot(watched);
            if (!snapshot.equals(lastApplied)) {
                var result = importer.importSnapshot(watched, selection != null, endedKeys);
                photoKeys = result.photoKeys();
                lastApplied = snapshot;
                report(result.counts());
            }
            // Cards, feedback and asynchronous rankings can change without a new DATA file.
            if (selection != null) publish(selection, candidates.photos(photoKeys));
        } catch (NoSuchFileException absent) {
            // The collector can start after BE. Do not erase the previously imported rows.
        } catch (IOException | RuntimeException failure) {
            log.warn("Police item refresh failed ({}), will retry", failure.getClass().getSimpleName());
        }
        if (custodySelection != null) {
            try {
                publish(custodySelection, candidates.custody());
            } catch (IOException | RuntimeException failure) {
                log.warn("Custody selection failed ({}), will retry", failure.getClass().getSimpleName());
            }
        }
    }

    private void refreshEnds() {
        try {
            var stamp = snapshot(custodyEnds);
            if (!stamp.equals(lastEnds)) {
                endedKeys.addAll(importer.importCustodyEnds(custodyEnds));
                lastEnds = stamp;
            }
        } catch (NoSuchFileException absent) {
            // Keep previously confirmed ends when the collector is offline.
        } catch (IOException | RuntimeException failure) {
            log.warn("Custody update failed ({}), will retry", failure.getClass().getSimpleName());
        }
    }

    private static Snapshot snapshot(Path path) throws IOException {
        var attributes = Files.readAttributes(path, BasicFileAttributes.class);
        return new Snapshot(attributes.fileKey(), attributes.lastModifiedTime(), attributes.size());
    }

    private void publish(Path target, byte[] json) throws IOException {
        candidates.validateOutput(target);
        var temp = Files.createTempFile(target.getParent(), ".selection-", ".tmp");
        try {
            Files.write(temp, json);
            if (target.equals(custodySelection) || lastApplied.equals(snapshot(watched))) {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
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
