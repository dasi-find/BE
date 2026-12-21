package com.dasifind.backend.domain.policeitem.importer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.nio.file.Path;

@Component
class PoliceItemImportRunner implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(PoliceItemImportRunner.class);
    private static final String OPTION = "refind.police-items-file";
    private final PoliceItemImporter importer;

    PoliceItemImportRunner(PoliceItemImporter importer) {
        this.importer = importer;
    }

    @Override
    public void run(ApplicationArguments args) {
        var paths = args.getOptionValues(OPTION);
        if (paths == null) return;
        if (paths.size() != 1 || paths.getFirst().isBlank()) {
            throw new IllegalArgumentException("Supply one local file using --" + OPTION);
        }
        var result = importer.importFile(Path.of(paths.getFirst()));
        log.info("Police item import complete: inserted={}, updated={}, unchanged={}",
                result.inserted(), result.updated(), result.unchanged());
    }
}
