package com.cib.hyperqcloud;

import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("app")
public record AppProperties(Bootstrap bootstrap, Duration tokenLifetime, Path workDirectory,
        Duration processTimeout, long maxExpandedBytes, int maxZipEntries, int maxPendingJobs,
        boolean workerEnabled, Path stressExecutable, Path restExecutable, Cos cos, Delivery delivery) {
    public record Bootstrap(String username, String password) { }
    public record Cos(String region, String bucket, String secretId, String secretKey,
                      String prefix, Duration downloadLifetime) { }
    public record Delivery(String endpoint, String token, Duration pollInterval, Duration requestTimeout,
                           Duration retryDelay, Duration maxRetryDelay, Duration downloadLifetime,
                           boolean logPayload) {
        public boolean enabled() { return endpoint != null && !endpoint.isBlank(); }
    }
}
