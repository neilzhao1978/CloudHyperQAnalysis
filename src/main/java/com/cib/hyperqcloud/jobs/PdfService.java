package com.cib.hyperqcloud.jobs;

import com.cib.hyperqcloud.ApiException;
import com.cib.hyperqcloud.AppProperties;
import com.cib.hyperqcloud.auth.AuthService.Identity;
import com.cib.hyperqcloud.storage.ObjectStore;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.io.OutputStream;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

@Service
public class PdfService {
    private static final Logger LOG = LoggerFactory.getLogger(PdfService.class);
    private final PdfRepository pdfs;
    private final JobRepository jobs;
    private final AppProperties properties;
    private final ObjectStore storage;
    private final ExamMetadataParser parser;
    private final ExamUploadAccess access;
    private final ArtifactCleanup cleanup;
    private boolean processing;
    private volatile boolean ready;

    public PdfService(PdfRepository pdfs, JobRepository jobs, AppProperties properties, ObjectStore storage,
                      ExamMetadataParser parser, ExamUploadAccess access, ArtifactCleanup cleanup) {
        this.pdfs = pdfs; this.jobs = jobs; this.properties = properties; this.storage = storage;
        this.parser = parser; this.access = access; this.cleanup = cleanup;
    }

    public PdfRepository.PdfUpload submit(Identity user, String examId, String requestedOrgId, MultipartFile file) throws IOException {
        String orgId = access.organization(user, examId, requestedOrgId);
        if (file.isEmpty()) throw new ApiException(HttpStatus.BAD_REQUEST, "Select a nonempty PDF file.");
        if (file.getSize() > 200L * 1024 * 1024) throw new ApiException(HttpStatus.CONTENT_TOO_LARGE, "PDF exceeds 200 MB.");
        String name = file.getOriginalFilename() == null ? "" : file.getOriginalFilename().replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1);
        if (name.length() > 255) throw new ApiException(HttpStatus.BAD_REQUEST, "Use a PDF filename under 256 characters.");
        var metadata = parser.parsePdf(name);
        String id = UUID.randomUUID().toString();
        Path directory = directory(id);
        Files.createDirectories(directory);
        try {
            Path pdf = directory.resolve(name);
            file.transferTo(pdf);
            try (var input = Files.newInputStream(pdf)) {
                if (!new String(input.readNBytes(5), StandardCharsets.US_ASCII).equals("%PDF-")) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, "The uploaded file is not a PDF.");
                }
            }
            var submission = pdfs.insert(id, user.username(), name, Files.size(pdf), fingerprint(pdf),
                    examId, orgId, user.admin(), metadata);
            if (submission.reused()) JobService.deleteDirectory(directory);
            id = submission.id();
        } catch (Exception e) {
            JobService.deleteDirectory(directory);
            throw e;
        }
        processReady();
        return get(id, user);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (properties.workerEnabled()) {
            ready = true;
            processReady();
        }
    }

    @Scheduled(fixedDelay = 5000)
    public void tick() { if (ready) processReady(); }

    public synchronized void processReady() {
        if (processing) return;
        processing = true;
        try {
            // Any remaining claim belongs to an interrupted previous attempt. Each attempt uses a new COS key.
            pdfs.recoverInterrupted();
            for (String id : pdfs.readyIds()) pdfs.claim(id).ifPresent(this::store);
            for (String version : pdfs.readyVersionIds()) pdfs.claimVersion(version).ifPresent(this::store);
            for (var pdf : pdfs.localCleanup()) {
                try {
                    JobService.deleteDirectory(directory(pdf.stagingId()));
                    pdfs.locallyDeleted(pdf.id(), pdf.stagingId());
                } catch (Exception e) { LOG.warn("Local cleanup is required for PDF {}", pdf.id()); }
            }
        } catch (Exception e) {
            LOG.warn("Pending PDF processing will retry: {}", e.getClass().getSimpleName());
        } finally {
            processing = false;
            cleanup.run();
        }
    }

    private void store(PdfRepository.UploadPlan plan) {
        try {
            Path file = directory(plan.pdf().stagingId()).resolve(plan.pdf().fileName());
            if (!Files.isRegularFile(file) || Files.size(file) != plan.pdf().sizeBytes()) {
                throw new IOException("Staged PDF is missing or incomplete.");
            }
            String url = storage.upload(plan.key(), file);
            pdfs.complete(plan, url);
        } catch (Exception e) {
            LOG.warn("PDF {} storage awaits retry: {}", plan.pdf().id(), e.getClass().getSimpleName());
            try { pdfs.failed(plan); }
            catch (Exception unavailable) { LOG.warn("PDF {} recovery will retry when the database is available", plan.pdf().id()); }
        }
    }

    private Path directory(String id) {
        return properties.workDirectory().toAbsolutePath().normalize().resolve("pending-pdfs").resolve(id);
    }

    private String fingerprint(Path file) throws IOException {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var input = new DigestInputStream(Files.newInputStream(file), digest)) {
                input.transferTo(OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    public List<PdfRepository.PdfUpload> list(Identity user) { return pdfs.list(user.username(), user.orgId(), user.admin()); }

    public PdfRepository.PdfUpload get(String id, Identity user) {
        return pdfs.find(id, user.username(), user.orgId(), user.admin())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "PDF upload not found."));
    }

    public boolean canAccess(String id, Identity user) {
        return pdfs.find(id, user.username(), user.orgId(), user.admin()).isPresent();
    }

    public Set<String> accessibleIds(List<String> ids, Identity user) {
        return pdfs.accessibleIds(ids, user.username(), user.orgId(), user.admin());
    }

    public URI download(String id, Identity user) {
        var pdf = get(id, user);
        if (!pdf.status().equals("STORED")) throw new ApiException(HttpStatus.CONFLICT, "This PDF is not stored in COS yet.");
        var artifact = jobs.artifacts(pdf.jobId()).stream().filter(a -> a.id().equals(id)).findFirst()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "PDF artifact not found."));
        return storage.downloadUrl(artifact.objectKey());
    }

    public List<PdfRepository.PdfVersion> versions(String id, Identity user) {
        get(id, user);
        return pdfs.versions(id);
    }

    public URI downloadVersion(String id, String versionId, Identity user) {
        var current = get(id, user);
        if (current.stagingId().equals(versionId)) return download(id, user);
        String key = pdfs.versionObjectKey(id, versionId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "Stored PDF version not found."));
        return storage.downloadUrl(key);
    }
}
