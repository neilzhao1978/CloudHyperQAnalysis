package com.cib.hyperqcloud.jobs;

import com.cib.hyperqcloud.storage.ObjectStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class ArtifactCleanup {
    private static final Logger LOG = LoggerFactory.getLogger(ArtifactCleanup.class);
    private final JobRepository jobs;
    private final ObjectStore storage;

    public ArtifactCleanup(JobRepository jobs, ObjectStore storage) {
        this.jobs = jobs;
        this.storage = storage;
    }

    public synchronized void run() {
        try {
            for (var artifact : jobs.pendingCleanup()) {
                try {
                    storage.delete(artifact.objectKey());
                    jobs.cleaned(artifact.id());
                } catch (Exception e) {
                    LOG.warn("Discarded COS artifact {} awaits cleanup", artifact.id());
                }
            }
        } catch (Exception e) {
            LOG.warn("Discarded artifact cleanup will retry on the next worker tick");
        }
    }
}
