package com.cib.hyperqcloud.jobs;

import com.cib.hyperqcloud.AppProperties;
import com.cib.hyperqcloud.storage.ObjectStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import org.springframework.stereotype.Component;

/**
 * A recording's original upload ZIP (XML plus any waveform files). It lives at
 * {@code WORK_DIRECTORY/<jobId>/upload.zip} while the job is processed and is archived in COS
 * beside the stored XML once the job finishes; after that the local file is only a cache.
 */
@Component
public class JobPackages {
    static final String ARCHIVE = "upload.zip";
    private final JobRepository jobs;
    private final AppProperties properties;
    private final ObjectStore storage;

    public JobPackages(JobRepository jobs, AppProperties properties, ObjectStore storage) {
        this.jobs = jobs; this.properties = properties; this.storage = storage;
    }

    public Path directory(String id) { return properties.workDirectory().toAbsolutePath().normalize().resolve(id); }
    public Path localArchive(String id) { return directory(id).resolve(ARCHIVE); }

    /** Whether retry or reanalysis can get the original ZIP, locally or from COS. */
    public boolean available(String id, String packageKey) {
        return packageKey != null || Files.isRegularFile(localArchive(id));
    }

    /** Uploads the local ZIP to COS once. Returns true when COS holds the job's package. */
    public boolean archive(String id) {
        if (jobs.packageKey(id).isPresent()) return true;
        Path local = localArchive(id);
        if (!Files.isRegularFile(local)) return false;
        String key = folder(id) + "/" + ARCHIVE;
        storage.upload(key, local);
        jobs.setPackageKey(id, key);
        return true;
    }

    /** Downloads the archived ZIP when the local copy is gone. Returns false when neither exists. */
    public boolean restoreLocal(String id) throws IOException {
        Path local = localArchive(id);
        if (Files.isRegularFile(local)) return true;
        var key = jobs.packageKey(id);
        if (key.isEmpty()) return false;
        Files.createDirectories(local.getParent());
        Path partial = local.resolveSibling(ARCHIVE + ".download");
        try {
            storage.download(key.get(), partial);
            Files.move(partial, local, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(partial);
        }
        return true;
    }

    // Beside the stored input XML: <prefix>/<org>/<stem>/<jobId>/upload.zip.
    private String folder(String id) {
        String prefix = properties.cos().prefix() == null ? "" : properties.cos().prefix().replaceAll("^/+|/+$", "");
        return jobs.artifacts(id).stream()
                .filter(a -> a.kind().equals("INPUT") && a.fileName().toLowerCase(Locale.ROOT).endsWith(".xml"))
                .map(a -> a.objectKey().substring(0, a.objectKey().lastIndexOf('/')))
                .findFirst().orElse((prefix.isEmpty() ? "" : prefix + "/") + id);
    }
}
