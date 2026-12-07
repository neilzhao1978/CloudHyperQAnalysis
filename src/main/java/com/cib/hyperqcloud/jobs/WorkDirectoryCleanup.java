package com.cib.hyperqcloud.jobs;

import com.cib.hyperqcloud.AppProperties;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Keeps WORK_DIRECTORY from growing. Runs on the job worker's thread, so it never overlaps
 * processing; the final delete goes through {@link JobService#discardLocal} so it cannot race
 * a retry or reanalysis request. A local ZIP is deleted only once COS holds a copy.
 */
@Component
public class WorkDirectoryCleanup {
    private static final Logger LOG = LoggerFactory.getLogger(WorkDirectoryCleanup.class);
    private static final Pattern JOB_DIRECTORY = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private final JobRepository jobs;
    private final JobPackages packages;
    private final JobService service;
    private final AppProperties properties;
    private final LocalCleanupProperties settings;
    private Instant nextSweep = Instant.MIN;

    public WorkDirectoryCleanup(JobRepository jobs, JobPackages packages, JobService service,
                                AppProperties properties, LocalCleanupProperties settings) {
        this.jobs = jobs; this.packages = packages; this.service = service;
        this.properties = properties; this.settings = settings;
    }

    /** After a job succeeds: archive its ZIP and remove its folder. On failure the sweep retries. */
    public void release(String id) {
        try {
            if (packages.archive(id)) service.discardLocal(id, this::removable);
        } catch (Exception e) {
            LOG.warn("Job {} keeps its local ZIP until COS archiving succeeds: {}", id, e.getClass().getSimpleName());
        }
    }

    public void sweepIfDue() {
        Instant now = Instant.now();
        if (now.isBefore(nextSweep)) return;
        nextSweep = now.plus(settings.interval());
        sweep();
    }

    /** One pass over WORK_DIRECTORY; returns how many folders were removed. */
    public int sweep() {
        Path root = properties.workDirectory().toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) return 0;
        List<Path> directories;
        try (var paths = Files.list(root)) { directories = paths.filter(Files::isDirectory).toList(); }
        catch (IOException e) { LOG.warn("Cannot list the work directory for cleanup"); return 0; }
        int archived = 0;
        int removed = 0;
        for (Path directory : directories) {
            String name = directory.getFileName().toString();
            try {
                if (name.startsWith("reanalysis-")) {
                    // Staging folders of interrupted reanalysis requests.
                    if (olderThan(directory, settings.staleTemp())) { JobService.deleteDirectory(directory); removed++; }
                    continue;
                }
                if (!JOB_DIRECTORY.matcher(name).matches()) continue; // pending-pdfs, java-sockets, ...
                var state = jobs.localState(name);
                if (state.isEmpty()) {
                    // A folder whose upload never became a job (interrupted or rejected request).
                    if (olderThan(directory, settings.staleTemp())) { JobService.deleteDirectory(directory); removed++; }
                    continue;
                }
                if (!removable(state.get())) continue;
                if (state.get().packageKey() == null && Files.isRegularFile(packages.localArchive(name))) {
                    if (archived >= settings.batchSize()) continue;
                    packages.archive(name);
                    archived++;
                }
                if (service.discardLocal(name, this::removable)) removed++;
            } catch (Exception e) {
                LOG.warn("Work directory cleanup skipped {}: {}", name, e.getClass().getSimpleName());
            }
        }
        if (archived > 0 || removed > 0) LOG.info("Work directory cleanup archived {} ZIPs to COS and removed {} folders", archived, removed);
        return removed;
    }

    // Succeeded jobs go at once; failed ones stay for diagnosis and quick retry until the retention ends.
    boolean removable(JobRepository.LocalState state) {
        return switch (state.status()) {
            case "SUCCEEDED" -> true;
            case "FAILED" -> state.finishedAt() != null
                    && state.finishedAt().plus(settings.failedRetention()).isBefore(Instant.now());
            default -> false;
        };
    }

    private static boolean olderThan(Path directory, java.time.Duration age) throws IOException {
        return Files.getLastModifiedTime(directory).toInstant().plus(age).isBefore(Instant.now());
    }
}
