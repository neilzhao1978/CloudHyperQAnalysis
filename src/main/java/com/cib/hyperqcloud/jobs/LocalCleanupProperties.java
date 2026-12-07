package com.cib.hyperqcloud.jobs;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Work-directory housekeeping. A recording's ZIP is archived in COS once its job finishes, so the
 * local copy is only a cache that retry and reanalysis download again when it is gone.
 *
 * @param interval        how often the worker sweeps WORK_DIRECTORY
 * @param failedRetention how long a failed recording's folder (ZIP and attempt logs) stays local
 * @param staleTemp       age after which leftover temporary or orphaned folders are removed
 * @param batchSize       most ZIPs one sweep uploads to COS, so a backlog cannot stall processing
 */
@ConfigurationProperties("app.local-cleanup")
public record LocalCleanupProperties(Duration interval, Duration failedRetention, Duration staleTemp, int batchSize) {
    public LocalCleanupProperties {
        if (interval == null) interval = Duration.ofHours(1);
        if (failedRetention == null) failedRetention = Duration.ofDays(30);
        if (staleTemp == null) staleTemp = Duration.ofDays(1);
        if (batchSize <= 0) batchSize = 50;
    }
}
