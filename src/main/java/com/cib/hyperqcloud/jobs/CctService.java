package com.cib.hyperqcloud.jobs;

import com.cib.hyperqcloud.ApiException;
import com.cib.hyperqcloud.AppProperties;
import com.cib.hyperqcloud.auth.AuthService.Identity;
import com.cib.hyperqcloud.storage.ObjectStore;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

@Service
public class CctService {
    private static final byte[] OLE2_MAGIC = {
            (byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0, (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1
    };

    private final JobRepository jobs;
    private final JobService jobService;
    private final AppProperties properties;
    private final ObjectStore storage;
    private final ExamMetadataParser metadataParser;
    private final ExamUploadAccess access;
    private final ArtifactCleanup cleanup;

    public CctService(JobRepository jobs, JobService jobService, AppProperties properties, ObjectStore storage,
                      ExamMetadataParser metadataParser, ExamUploadAccess access, ArtifactCleanup cleanup) {
        this.jobs = jobs;
        this.jobService = jobService;
        this.properties = properties;
        this.storage = storage;
        this.metadataParser = metadataParser;
        this.access = access;
        this.cleanup = cleanup;
    }

    public synchronized JobService.JobView submit(Identity user, String requestedOrgId, MultipartFile file) throws IOException {
        String orgId = access.organization(user, null, requestedOrgId);
        if (file.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Select a nonempty CCT XLS file.");
        }
        if (file.getSize() > 200L * 1024 * 1024) {
            throw new ApiException(HttpStatus.CONTENT_TOO_LARGE, "CCT file exceeds 200 MB.");
        }
        String name = file.getOriginalFilename() == null ? "" : file.getOriginalFilename().replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1);
        if (name.length() > 255) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Use a CCT filename under 256 characters.");
        }
        var metadata = metadataParser.parseCct(name);
        String id = UUID.randomUUID().toString();
        Path directory = properties.workDirectory().toAbsolutePath().normalize().resolve("pending-cct").resolve(id);
        Files.createDirectories(directory);
        String objectKey = null;
        try {
            Path staged = directory.resolve(name);
            file.transferTo(staged);
            try (var input = Files.newInputStream(staged)) {
                if (!Arrays.equals(input.readNBytes(OLE2_MAGIC.length), OLE2_MAGIC)) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, "The uploaded file is not a valid XLS file.");
                }
            }
            String fingerprint = fingerprint(staged);
            var duplicate = jobs.duplicate(user.username(), orgId, fingerprint);
            if (duplicate.isPresent()) {
                return jobService.get(duplicate.get().id(), user);
            }
            String prefix = properties.cos().prefix().replaceAll("^/+|/+$", "");
            objectKey = (prefix.isEmpty() ? "" : prefix + "/") + orgId + "/" + metadata.recordingStem()
                    + "/" + id + "/" + name;
            String objectUrl = storage.upload(objectKey, staged);
            var artifact = new JobRepository.StoredArtifact(name, objectKey, objectUrl, Files.size(staged));
            jobs.insertCct(id, user.username(), name, orgId, metadata, artifact, fingerprint);
        } catch (Exception e) {
            if (objectKey != null) {
                try {
                    storage.delete(objectKey);
                } catch (Exception deleteFailure) {
                    e.addSuppressed(deleteFailure);
                }
            }
            throw e;
        } finally {
            JobService.deleteDirectory(directory);
        }
        cleanup.run();
        return jobService.get(id, user);
    }

    private String fingerprint(Path file) throws IOException {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var input = new DigestInputStream(Files.newInputStream(file), digest)) {
                input.transferTo(OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
