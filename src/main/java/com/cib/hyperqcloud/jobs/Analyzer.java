package com.cib.hyperqcloud.jobs;

import java.nio.file.Path;
import java.util.List;

public interface Analyzer {
    List<Path> analyze(AnalysisType type, Path xml, Path jobDirectory) throws Exception;
}
