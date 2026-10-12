package com.cib.workflow.storage;

import java.nio.file.Path;
import java.net.URI;

public interface ObjectStore {
    String upload(String key, Path file);
    URI downloadUrl(String key);
    void delete(String key);
}
