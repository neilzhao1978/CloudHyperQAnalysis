package com.cib.hyperqcloud.storage;

import com.cib.hyperqcloud.AppProperties;
import com.qcloud.cos.COSClient;
import com.qcloud.cos.ClientConfig;
import com.qcloud.cos.auth.BasicCOSCredentials;
import com.qcloud.cos.http.HttpMethodName;
import com.qcloud.cos.http.HttpProtocol;
import com.qcloud.cos.model.GetObjectRequest;
import com.qcloud.cos.region.Region;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("!test")
public class CosObjectStore implements ObjectStore {
    private final COSClient client;
    private final AppProperties.Cos settings;

    public CosObjectStore(AppProperties properties) {
        settings = properties.cos();
        if (settings.bucket().isBlank() || settings.secretId().isBlank() || settings.secretKey().isBlank()) {
            throw new IllegalStateException("Set COS_BUCKET, COS_REGION, COS_SECRET_ID and COS_SECRET_KEY.");
        }
        var config = new ClientConfig(new Region(settings.region()));
        config.setHttpProtocol(HttpProtocol.https);
        config.setConnectionTimeout(10_000);
        config.setSocketTimeout(60_000);
        client = new COSClient(new BasicCOSCredentials(settings.secretId(), settings.secretKey()), config);
    }

    @Override
    public String upload(String key, Path file) {
        client.putObject(settings.bucket(), key, file.toFile());
        // Store the stable object URL; generate expiring signatures only on authorized download.
        return client.getObjectUrl(settings.bucket(), key).toString();
    }

    @Override
    public URI downloadUrl(String key) { return downloadUrl(key, settings.downloadLifetime()); }

    @Override
    public URI downloadUrl(String key, Duration lifetime) {
        return URI.create(client.generatePresignedUrl(settings.bucket(), key,
                Date.from(Instant.now().plus(lifetime)), HttpMethodName.GET).toString());
    }

    @Override
    public void download(String key, Path target) {
        client.getObject(new GetObjectRequest(settings.bucket(), key), target.toFile());
    }

    @Override
    public void delete(String key) { client.deleteObject(settings.bucket(), key); }

    @PreDestroy
    public void close() { client.shutdown(); }
}
