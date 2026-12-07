package com.cib.hyperqcloud.storage;

import java.nio.file.Path;
import java.net.URI;
import java.time.Duration;

public interface ObjectStore {
    String upload(String key, Path file);
    URI downloadUrl(String key);
    URI downloadUrl(String key, Duration lifetime);
    void download(String key, Path target);
    void delete(String key);
}
