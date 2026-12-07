package com.cib.hyperqcloud.jobs;

import com.cib.hyperqcloud.auth.AuthService;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.net.URI;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/jobs")
public class JobController {
    private final JobService jobs;
    public JobController(JobService jobs) { this.jobs = jobs; }
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<JobService.JobView> submit(@RequestParam(defaultValue = "AUTO") AnalysisType type,
            @RequestParam(required = false) String examId, @RequestParam(required = false) String orgId,
            @RequestPart("file") MultipartFile file, @AuthenticationPrincipal AuthService.Identity user) throws IOException {
        var result = jobs.submit(user, type, examId, orgId, file);
        return ResponseEntity.accepted().location(URI.create("/api/jobs/" + result.job().id())).body(result);
    }
    @GetMapping
    public List<JobRepository.Job> list(@AuthenticationPrincipal AuthService.Identity user) { return jobs.list(user); }
    @PostMapping("/{id}/retry")
    public ResponseEntity<JobService.JobView> retry(@PathVariable String id,
            @AuthenticationPrincipal AuthService.Identity user) {
        return ResponseEntity.accepted().location(URI.create("/api/jobs/" + id)).body(jobs.retry(id, user));
    }
    @GetMapping("/{id}")
    public JobService.JobView get(@PathVariable String id, @AuthenticationPrincipal AuthService.Identity user) {
        return jobs.get(id, user);
    }
    @PostMapping("/{id}/reanalyze")
    public ResponseEntity<JobService.JobView> reanalyze(@PathVariable String id,
            @RequestPart(value = "file", required = false) MultipartFile file,
            @AuthenticationPrincipal AuthService.Identity user) throws IOException {
        return ResponseEntity.accepted().location(URI.create("/api/jobs/" + id)).body(jobs.reanalyze(id, user, file));
    }
    @GetMapping("/{id}/outputs/{artifactId}/download")
    public Map<String, URI> download(@PathVariable String id, @PathVariable String artifactId,
                                     @AuthenticationPrincipal AuthService.Identity user) {
        return Map.of("url", jobs.download(id, artifactId, "OUTPUT", user));
    }
    @GetMapping("/{id}/inputs/{artifactId}/download")
    public Map<String, URI> downloadInput(@PathVariable String id, @PathVariable String artifactId,
                                          @AuthenticationPrincipal AuthService.Identity user) {
        return Map.of("url", jobs.download(id, artifactId, "INPUT", user));
    }
    @GetMapping("/{id}/input/download")
    public Map<String, URI> downloadInput(@PathVariable String id,
                                          @AuthenticationPrincipal AuthService.Identity user) {
        return Map.of("url", jobs.downloadInput(id, user));
    }
}
