package com.cib.hyperqcloud.jobs;

import com.cib.hyperqcloud.AppProperties;
import com.cib.hyperqcloud.storage.ObjectStore;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class JobWorker {
    private static final Logger LOG = LoggerFactory.getLogger(JobWorker.class);
    static final int LOCK_CONFLICT_ATTEMPTS = 3;
    private final JobRepository jobs;
    private final AppProperties properties;
    private final ZipExtractor zip;
    private final RecordingInspector inspector;
    private final Analyzer analyzer;
    private final ObjectStore storage;
    private final ArtifactCleanup cleanup;
    private final JobPackages packages;
    private final WorkDirectoryCleanup localCleanup;
    private final LongSupplier nanoTime;
    private volatile boolean ready;
    private FileChannel lockChannel;
    private FileLock lock;

    @Autowired
    public JobWorker(JobRepository jobs, AppProperties properties, ZipExtractor zip,
                     RecordingInspector inspector, Analyzer analyzer, ObjectStore storage, ArtifactCleanup cleanup,
                     JobPackages packages, WorkDirectoryCleanup localCleanup) {
        this(jobs, properties, zip, inspector, analyzer, storage, cleanup, packages, localCleanup, System::nanoTime);
    }

    public JobWorker(JobRepository jobs, AppProperties properties, ZipExtractor zip,
                     RecordingInspector inspector, Analyzer analyzer, ObjectStore storage, ArtifactCleanup cleanup,
                     JobPackages packages, WorkDirectoryCleanup localCleanup, LongSupplier nanoTime) {
        this.jobs = jobs; this.properties = properties; this.zip = zip;
        this.inspector = inspector; this.analyzer = analyzer; this.storage = storage;
        this.cleanup = cleanup;
        this.packages = packages; this.localCleanup = localCleanup;
        this.nanoTime = nanoTime;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() throws IOException {
        if (!properties.workerEnabled()) return;
        Files.createDirectories(properties.workDirectory());
        lockChannel = FileChannel.open(properties.workDirectory().resolve("worker.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        lock = lockChannel.tryLock();
        if (lock == null) throw new IllegalStateException("Another worker is using WORK_DIRECTORY.");
        jobs.interruptedJobs();
        ready = true;
    }

    @Scheduled(fixedDelay = 1000)
    public void tick() {
        if (ready) {
            cleanup.run();
            retryingLockConflicts(jobs::claimNext).ifPresent(this::process);
            // Same thread as processing, so a sweep never touches a job folder in use.
            localCleanup.sweepIfDue();
        }
    }

    public void process(JobRepository.Job job) {
        Path directory = properties.workDirectory().toAbsolutePath().normalize().resolve(job.id());
        String attemptLogId = job.attemptCount() + "-" + UUID.randomUUID();
        List<String> attemptedKeys = new ArrayList<>();
        boolean persisted = false;
        try {
            if (!jobs.isRunning(job.id())) return;
            // A retry starts from the retained ZIP, not partial files from the previous attempt.
            JobService.deleteDirectory(directory.resolve("input"));
            // A finished job's local ZIP may have been cleaned up; fetch the copy archived in COS.
            if (!packages.restoreLocal(job.id())) {
                throw new InvalidPackageException("The saved recording ZIP is unavailable. Upload the original ZIP again.");
            }
            Path xml = zip.extract(directory.resolve("upload.zip"), directory.resolve("input"));
            AnalysisType detected = inspector.inspect(xml, directory.resolve("input"));
            if (job.requestedType() != AnalysisType.AUTO && job.requestedType() != detected) {
                throw new InvalidPackageException("Selected analysis type does not match the recording XML. Use automatic detection or the correct type.");
            }
            if (!retryingLockConflicts(() -> jobs.detected(job.id(), detected))) return;
            List<Path> outputs;
            long analysisStart = nanoTime.getAsLong();
            try {
                outputs = analyzer.analyze(detected, xml, directory);
            } finally {
                long durationMs = TimeUnit.NANOSECONDS.toMillis(nanoTime.getAsLong() - analysisStart);
                jobs.recordAnalysisDuration(job.id(), durationMs);
                LOG.info("Job {} analysis and report generation took {} ms", job.id(), durationMs);
            }
            if (!jobs.isRunning(job.id())) return;
            if (outputs.isEmpty()) throw new AnalyzerException("The analyzer produced no output files.");
            // Finish and validate every output before starting any COS uploads.
            for (Path output : outputs) {
                if (!Files.isRegularFile(output) || Files.size(output) == 0) {
                    throw new AnalyzerException("Analysis or report generation produced a missing or empty output file.");
                }
            }
            List<JobRepository.StoredArtifact> stored = new ArrayList<>();
            String prefix = properties.cos().prefix().replaceAll("^/+|/+$", "");
            String folder = jobs.artifacts(job.id()).stream().filter(a -> a.kind().equals("INPUT")
                            && a.fileName().toLowerCase(java.util.Locale.ROOT).endsWith(".xml"))
                    .map(a -> a.objectKey().substring(0, a.objectKey().lastIndexOf('/')))
                    .findFirst().orElse((prefix.isEmpty() ? "" : prefix + "/") + job.id());
            for (Path output : outputs) {
                if (!jobs.isRunning(job.id())) return;
                String key = folder + "/" + UUID.randomUUID() + extension(output);
                attemptedKeys.add(key);
                String url = storage.upload(key, output);
                stored.add(new JobRepository.StoredArtifact(output.getFileName().toString(), key, url, Files.size(output)));
            }
            persisted = retryingLockConflicts(() -> jobs.complete(job.id(), stored));
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            String reason = e instanceof InvalidPackageException || e instanceof AnalyzerException ? e.getMessage()
                    : "Processing or output storage failed. Check server configuration and the local job log.";
            LOG.warn("Job {} attempt {} failed: {}", job.id(), job.attemptCount(), e.getClass().getSimpleName());
            try {
                Files.createDirectories(directory.resolve("attempts"));
                var details = new java.io.StringWriter();
                e.printStackTrace(new java.io.PrintWriter(details));
                Files.writeString(directory.resolve("attempts/failure-" + attemptLogId + ".log"), details.toString());
            } catch (IOException logFailure) { LOG.warn("Could not save failure details for job {}", job.id()); }
            retryingLockConflicts(() -> { jobs.fail(job.id(), reason); return null; });
        } finally {
            for (String logName : List.of("analyzer.log", "report.log")) {
                try {
                    Path log = directory.resolve(logName);
                    if (Files.isRegularFile(log)) {
                        Files.createDirectories(directory.resolve("attempts"));
                        Files.move(log, directory.resolve("attempts/" + attemptLogId + "-" + logName),
                                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                } catch (IOException logFailure) { LOG.warn("Could not retain attempt log for job {}", job.id()); }
            }
            if (!persisted) {
                try { jobs.queueCleanup(attemptedKeys); }
                catch (Exception unavailable) {
                    LOG.warn("Could not queue incomplete COS outputs for job {}; attempting removal directly", job.id());
                    for (String key : attemptedKeys) {
                        try { storage.delete(key); }
                        catch (Exception e) { LOG.warn("Could not remove incomplete COS output for job {}", job.id()); }
                    }
                }
            }
            cleanup.run();
            if (persisted) {
                try {
                    // Keep only the input package until it is archived in COS for retry and reanalysis.
                    try (var paths = Files.list(directory)) {
                        for (Path path : paths.filter(p -> !p.getFileName().toString().equals("upload.zip")).toList()) {
                            JobService.deleteDirectory(path);
                        }
                    }
                }
                catch (IOException e) { LOG.warn("Local cleanup is required for completed job {}", job.id()); }
                localCleanup.release(job.id());
            }
        }
    }
    /**
     * Repeats a database step that lost a deadlock or lock wait. Each step is one transaction that
     * rolls back completely, so repeating it is safe and avoids redoing the analysis on a later attempt.
     */
    static <T> T retryingLockConflicts(Supplier<T> step) {
        for (int attempt = 1; ; attempt++) {
            try {
                return step.get();
            } catch (PessimisticLockingFailureException e) {
                if (attempt >= LOCK_CONFLICT_ATTEMPTS) throw e;
                LOG.info("Database lock conflict ({}); repeating the step", e.getClass().getSimpleName());
            }
        }
    }
    private String extension(Path output) {
        String name = output.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        if (name.endsWith("_bsp")) return ".bsp";
        int dot = name.lastIndexOf('.');
        return dot >= 0 ? name.substring(dot) : ".bin";
    }
    @PreDestroy
    public void stop() throws IOException {
        ready = false;
        if (lock != null) lock.close();
        if (lockChannel != null) lockChannel.close();
    }
}
