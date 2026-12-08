package com.cib.hyperqcloud.jobs;

import com.cib.hyperqcloud.ApiException;
import com.cib.hyperqcloud.AppProperties;
import com.cib.hyperqcloud.auth.AuthService.Identity;
import com.cib.hyperqcloud.delivery.ExamDeliveryRepository;
import com.cib.hyperqcloud.storage.ObjectStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

@Service
public class JobService {
    private final JobRepository jobs;
    private final AppProperties properties;
    private final ObjectStore storage;
    private final ZipExtractor zip;
    private final ExamMetadataParser metadataParser;
    private final RecordingInspector inspector;
    private final ArtifactCleanup cleanup;
    private final PdfService pdfs;
    private final ExamUploadAccess access;
    private final ExamDeliveryRepository deliveries;
    private final JobPackages packages;
    public JobService(JobRepository jobs, AppProperties properties, ObjectStore storage,
                      ZipExtractor zip, ExamMetadataParser metadataParser, RecordingInspector inspector,
                      ArtifactCleanup cleanup, PdfService pdfs, ExamUploadAccess access,
                      ExamDeliveryRepository deliveries, JobPackages packages) {
        this.jobs = jobs; this.properties = properties; this.storage = storage;
        this.zip = zip; this.metadataParser = metadataParser; this.inspector = inspector;
        this.cleanup = cleanup;
        this.pdfs = pdfs; this.access = access; this.deliveries = deliveries;
        this.packages = packages;
    }

    /**
     * Removes a finished job's local folder when the predicate still holds. Synchronized with
     * retry and reanalysis, which put a ZIP back in that folder before queueing the job.
     * The only copy of a ZIP is never removed: it must be archived in COS first.
     */
    public synchronized boolean discardLocal(String id, Predicate<JobRepository.LocalState> removable) throws IOException {
        var state = jobs.localState(id);
        if (state.isEmpty() || !removable.test(state.get())) return false;
        if (state.get().packageKey() == null && Files.isRegularFile(savedArchive(id))) return false;
        deleteDirectory(packages.directory(id));
        return true;
    }

    public synchronized JobView submit(Identity user, AnalysisType type, String examId, String requestedOrgId,
                                       MultipartFile file) throws IOException {
        if (type == AnalysisType.CCT) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Use /api/cct to upload CCT files.");
        }
        if (type == AnalysisType.SZY) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Use /api/szy to upload SZY files.");
        }
        String orgId = access.organization(user, examId, requestedOrgId);
        if (file.isEmpty()) throw new ApiException(HttpStatus.BAD_REQUEST, "Select a nonempty ZIP package.");
        if (file.getSize() > 200L * 1024 * 1024) throw new ApiException(HttpStatus.CONTENT_TOO_LARGE, "ZIP exceeds 200 MB.");
        String name = file.getOriginalFilename() == null ? "recording.zip" : file.getOriginalFilename().replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1);
        if (name.length() > 255 || !name.toLowerCase(java.util.Locale.ROOT).endsWith(".zip")) throw new ApiException(HttpStatus.BAD_REQUEST, "Select a ZIP file with a name under 256 characters.");
        String id = UUID.randomUUID().toString();
        Path directory = properties.workDirectory().toAbsolutePath().normalize().resolve(id);
        Files.createDirectories(directory);
        String inputKey = null;
        try {
            file.transferTo(directory.resolve("upload.zip"));
            Path input = directory.resolve("input");
            Path xml = zip.extract(directory.resolve("upload.zip"), input);
            var metadata = metadataParser.parse(xml);
            AnalysisType detected = inspector.inspect(xml, input);
            if (type != AnalysisType.AUTO && type != detected) {
                throw new InvalidPackageException("Selected analysis type does not match the recording XML. Use automatic detection or the correct type.");
            }
            jobs.validateExam(examId, user.username(), orgId, user.admin(), metadata);
            String fingerprint = RecordingFingerprint.of(xml, input);
            var duplicate = jobs.duplicate(user.username(), orgId, fingerprint);
            if (duplicate.isPresent()) {
                var existing = duplicate.get();
                if (examId != null && !examId.isBlank() && !examId.equals(existing.examId())) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, "An identical XML belongs to another exam. Select that exam or use automatic matching.");
                }
                if (existing.status().equals("FAILED")) {
                    requireQueueCapacity();
                    Path saved = properties.workDirectory().toAbsolutePath().normalize().resolve(existing.id());
                    Files.createDirectories(saved);
                    Files.copy(directory.resolve("upload.zip"), saved.resolve("upload.zip"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    jobs.retry(existing.id());
                }
                deleteDirectory(directory);
                return get(existing.id(), user);
            }
            requireQueueCapacity();
            String prefix = properties.cos().prefix().replaceAll("^/+|/+$", "");
            String stem = xml.getFileName().toString().replaceFirst("(?i)\\.xml$", "");
            inputKey = (prefix.isEmpty() ? "" : prefix + "/") + orgId + "/" + stem + "/" + id
                    + "/" + xml.getFileName();
            String inputUrl = storage.upload(inputKey, xml);
            var artifact = new JobRepository.StoredArtifact(xml.getFileName().toString(), inputKey,
                    inputUrl, Files.size(xml));
            deleteDirectory(input);
            jobs.insert(id, user.username(), name, type, detected, examId, orgId, user.admin(), metadata, artifact, fingerprint);
        } catch (Exception e) {
            if (inputKey != null) {
                try { storage.delete(inputKey); }
                catch (Exception cleanup) { e.addSuppressed(cleanup); }
            }
            deleteDirectory(directory);
            throw e;
        }
        cleanup.run();
        pdfs.processReady();
        return get(id, user);
    }
    public synchronized JobView retry(String id, Identity user) {
        var job = owned(id, user);
        if ("CCT".equals(job.analysisType())) {
            throw new ApiException(HttpStatus.CONFLICT, "CCT exams do not run ECG analysis.");
        }
        if ("SZY".equals(job.analysisType())) {
            throw new ApiException(HttpStatus.CONFLICT, "SZY exams do not run ECG analysis.");
        }
        if (List.of("QUEUED", "RUNNING", "RETRY").contains(job.status())) return get(id, user);
        if (!job.status().equals("FAILED")) throw new ApiException(HttpStatus.CONFLICT, "Only failed recordings can be retried.");
        // The worker downloads a ZIP archived in COS when the local copy was cleaned up.
        if (!packages.available(id, jobs.packageKey(id).orElse(null))) throw new ApiException(HttpStatus.CONFLICT,
                "Saved ZIP is unavailable. Upload the original ZIP again to retry.");
        requireQueueCapacity();
        jobs.retry(id);
        return get(id, user);
    }
    private void requireQueueCapacity() {
        if (jobs.pending() >= properties.maxPendingJobs()) throw new ApiException(HttpStatus.TOO_MANY_REQUESTS,
                "The processing queue is full. Try again later.");
    }
    public synchronized JobView reanalyze(String id, Identity user, MultipartFile file) throws IOException {
        var job = owned(id, user);
        if ("CCT".equals(job.analysisType())) {
            throw new ApiException(HttpStatus.CONFLICT, "CCT exams do not run ECG analysis.");
        }
        if ("SZY".equals(job.analysisType())) {
            throw new ApiException(HttpStatus.CONFLICT, "SZY exams do not run ECG analysis.");
        }
        if (List.of("QUEUED", "RUNNING", "RETRY").contains(job.status())) return get(id, user);
        if (!List.of("SUCCEEDED", "FAILED").contains(job.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "Only completed or failed recordings can be reanalyzed.");
        }
        requireQueueCapacity();
        Path archive = savedArchive(id);
        if (file != null) {
            if (file.isEmpty() || file.getSize() > 200L * 1024 * 1024) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "Select a nonempty original ZIP under 200 MB.");
            }
            Path root = properties.workDirectory().toAbsolutePath().normalize();
            Files.createDirectories(root);
            Path staging = Files.createTempDirectory(root, "reanalysis-");
            try {
                file.transferTo(staging.resolve("upload.zip"));
                Path input = staging.resolve("input");
                Path xml = zip.extract(staging.resolve("upload.zip"), input);
                inspector.inspect(xml, input);
                if (!jobs.matchesFingerprint(id, RecordingFingerprint.of(xml, input))) {
                    throw new ApiException(HttpStatus.CONFLICT,
                            "The ZIP must contain the exact original XML and waveform files for this recording.");
                }
                Files.createDirectories(archive.getParent());
                Files.copy(staging.resolve("upload.zip"), archive, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } finally {
                deleteDirectory(staging);
            }
        }
        if (!packages.available(id, jobs.packageKey(id).orElse(null))) restoreFromStoredXml(id, archive);
        jobs.reanalyze(id);
        return get(id, user);
    }
    /**
     * Rebuilds the analysis package from the stored input XML when the retained ZIP is gone
     * (successful jobs from older versions deleted it). Only XML-only recordings can be
     * restored this way; external FUL waveforms are never stored in COS.
     */
    private void restoreFromStoredXml(String id, Path archive) throws IOException {
        var stored = jobs.artifacts(id).stream()
                .filter(a -> "INPUT".equals(a.kind()) && a.fileName().toLowerCase(java.util.Locale.ROOT).endsWith(".xml"))
                .findFirst()
                .orElseThrow(() -> new ApiException(HttpStatus.CONFLICT,
                        "The stored recording XML is unavailable, so this recording cannot be reanalyzed."));
        Path root = properties.workDirectory().toAbsolutePath().normalize();
        Files.createDirectories(root);
        Path staging = Files.createTempDirectory(root, "reanalysis-");
        try {
            Path input = staging.resolve("input");
            Files.createDirectories(input);
            Path xml = input.resolve(stored.fileName());
            try { storage.download(stored.objectKey(), xml); }
            catch (RuntimeException e) {
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "The stored recording XML could not be downloaded. Try again later.");
            }
            try { inspector.inspect(xml, input); }
            catch (InvalidPackageException e) {
                if (!e.getMessage().contains("waveform")) throw e;
                throw new ApiException(HttpStatus.CONFLICT,
                        "This recording references waveform files that are not stored on the server, so it cannot be reanalyzed from its XML alone.");
            }
            Path packageZip = staging.resolve("upload.zip");
            try (var out = new java.util.zip.ZipOutputStream(Files.newOutputStream(packageZip))) {
                out.putNextEntry(new java.util.zip.ZipEntry(stored.fileName()));
                Files.copy(xml, out);
                out.closeEntry();
            }
            Files.createDirectories(archive.getParent());
            Files.copy(packageZip, archive, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } finally {
            deleteDirectory(staging);
        }
    }
    private Path savedArchive(String id) { return packages.localArchive(id); }
    public List<JobRepository.Job> list(Identity user) { return jobs.list(user.username(), user.orgId(), user.admin()); }
    public List<JobRepository.Exam> exams(Identity user) { return jobs.exams(user.username(), user.orgId(), user.admin()); }

    @Transactional(readOnly = true)
    public List<ExamView> recentExams(Identity user) {
        return examViews(jobs.recentExams(user.username(), user.orgId(), user.admin()), user);
    }

    @Transactional(readOnly = true)
    public ExamPage examHistory(Identity user, int page, int size) {
        return examHistory(user, page, size, JobRepository.ExamFilter.NONE);
    }

    @Transactional(readOnly = true)
    public ExamPage examHistory(Identity user, int page, int size, JobRepository.ExamFilter filter) {
        if (page < 0) throw new ApiException(HttpStatus.BAD_REQUEST, "Exam page must be zero or greater.");
        if (size < 1 || size > 100) throw new ApiException(HttpStatus.BAD_REQUEST, "Page size must be between 1 and 100.");
        var items = examViews(jobs.examPage(user.username(), user.orgId(), user.admin(), filter, page, size), user);
        return new ExamPage(items, page, size,
                jobs.examCount(user.username(), user.orgId(), user.admin(), filter));
    }

    /** Normalizes the history search parameters: blanks are ignored, type is STRESS or REST. */
    public static JobRepository.ExamFilter examFilter(String keyword, String orgId, LocalDate from, LocalDate to,
                                                      String type) {
        keyword = keyword == null || keyword.isBlank() ? null : keyword.strip();
        if (keyword != null && keyword.length() > 100)
            throw new ApiException(HttpStatus.BAD_REQUEST, "Search text must be at most 100 characters.");
        orgId = orgId == null || orgId.isBlank() ? null : orgId.strip();
        if (from != null && to != null && from.isAfter(to))
            throw new ApiException(HttpStatus.BAD_REQUEST, "The start date must not be after the end date.");
        String storedType = null;
        if (type != null && !type.isBlank()) {
            storedType = switch (type.strip().toUpperCase(java.util.Locale.ROOT)) {
                case "STRESS" -> "Stress";
                case "REST" -> "Rest";
                case "CCT" -> "CCT";
                case "SZY" -> "SZY";
                default -> throw new ApiException(HttpStatus.BAD_REQUEST, "Exam type must be STRESS, REST, CCT, or SZY.");
            };
        }
        return new JobRepository.ExamFilter(keyword, orgId, from, to, storedType);
    }

    private List<ExamView> examViews(List<JobRepository.Exam> recent, Identity user) {
        var recordings = jobs.recordingsForExams(recent.stream().map(JobRepository.Exam::id).toList(),
                user.username(), user.orgId(), user.admin());
        var artifacts = jobs.artifactsForJobs(recordings.stream().map(JobRepository.Job::id).toList());
        var packageKeys = jobs.packageKeys(recordings.stream().map(JobRepository.Job::id).toList());
        var jobById = recordings.stream().collect(Collectors.toMap(JobRepository.Job::id, java.util.function.Function.identity()));
        var accessiblePdfs = pdfs.accessibleIds(artifacts.entrySet().stream()
                .flatMap(entry -> entry.getValue().stream()
                        .filter(a -> a.kind().equals("INPUT") && !isJobInput(jobById.get(entry.getKey()), a)))
                .map(JobRepository.Artifact::id).toList(), user);
        var grouped = recordings.stream().collect(Collectors.groupingBy(JobRepository.Job::examId,
                Collectors.mapping(job -> view(job, artifacts.getOrDefault(job.id(), List.of()), accessiblePdfs::contains,
                        packageKeys.get(job.id())), Collectors.toList())));
        var delivery = deliveries.states(recent.stream().map(JobRepository.Exam::id).toList());
        return recent.stream().map(exam -> new ExamView(exam, grouped.getOrDefault(exam.id(), List.of()),
                delivery.get(exam.id()))).toList();
    }

    public JobView get(String id, Identity user) {
        var job = owned(id, user);
        var artifacts = jobs.artifacts(id);
        return view(job, artifacts, artifactId -> pdfs.canAccess(artifactId, user), jobs.packageKey(id).orElse(null));
    }
    private JobView view(JobRepository.Job job, List<JobRepository.Artifact> artifacts, Predicate<String> pdfAccess,
                         String packageKey) {
        return new JobView(job, artifacts.stream().filter(a -> a.kind().equals("INPUT")
                        && (isJobInput(job, a) || pdfAccess.test(a.id()))).toList(),
                artifacts.stream().filter(a -> a.kind().equals("OUTPUT")).toList(), packages.available(job.id(), packageKey));
    }
    public java.net.URI download(String id, String artifactId, String kind, Identity user) {
        var job = owned(id, user);
        var artifact = jobs.artifacts(id).stream()
                .filter(a -> a.id().equals(artifactId) && a.kind().equals(kind)
                        && (!kind.equals("INPUT") || isJobInput(job, a) || pdfs.canAccess(a.id(), user))).findFirst()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "Artifact not found."));
        return storage.downloadUrl(artifact.objectKey());
    }
    public java.net.URI downloadInput(String id, Identity user) {
        var job = owned(id, user);
        var artifact = jobs.artifacts(id).stream().filter(a -> a.kind().equals("INPUT") && isJobInput(job, a)).findFirst()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "Input not found."));
        return storage.downloadUrl(artifact.objectKey());
    }
    private JobRepository.Job owned(String id, Identity user) {
        return jobs.find(id, user.username(), user.orgId(), user.admin())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "Job not found."));
    }
    private boolean isJobInput(JobRepository.Job job, JobRepository.Artifact artifact) {
        String lower = artifact.fileName().toLowerCase(java.util.Locale.ROOT);
        if (lower.endsWith(".xml")) return true;
        if (job != null && "CCT".equals(job.analysisType()) && lower.endsWith(".xls")) return true;
        return job != null && "SZY".equals(job.analysisType()) && lower.endsWith(".pdf");
    }
    public static void deleteDirectory(Path directory) throws IOException {
        if (!Files.exists(directory)) return;
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }
    public record JobView(JobRepository.Job job, List<JobRepository.Artifact> inputs,
                          List<JobRepository.Artifact> outputs, boolean savedZipAvailable) { }
    public record ExamView(JobRepository.Exam exam, List<JobView> recordings,
                           ExamDeliveryRepository.DeliveryState delivery) { }
    public record ExamPage(List<ExamView> items, int page, int pageSize, long total) { }
}
