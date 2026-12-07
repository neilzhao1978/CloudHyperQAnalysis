package com.cib.hyperqcloud.jobs;

import com.cib.hyperqcloud.auth.AuthService.Identity;
import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/pdfs")
public class PdfController {
    private final PdfService pdfs;
    public PdfController(PdfService pdfs) { this.pdfs = pdfs; }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<PdfRepository.PdfUpload> submit(@RequestParam(required = false) String examId,
            @RequestParam(required = false) String orgId, @RequestPart("file") MultipartFile file,
            @AuthenticationPrincipal Identity user) throws IOException {
        var pdf = pdfs.submit(user, examId, orgId, file);
        return ResponseEntity.accepted().location(URI.create("/api/pdfs/" + pdf.id())).body(pdf);
    }

    @GetMapping
    public List<PdfRepository.PdfUpload> list(@AuthenticationPrincipal Identity user) { return pdfs.list(user); }

    @GetMapping("/{id}")
    public PdfRepository.PdfUpload get(@PathVariable String id, @AuthenticationPrincipal Identity user) { return pdfs.get(id, user); }

    @GetMapping("/{id}/download")
    public Map<String, URI> download(@PathVariable String id, @AuthenticationPrincipal Identity user) {
        return Map.of("url", pdfs.download(id, user));
    }

    @GetMapping("/{id}/versions")
    public List<PdfRepository.PdfVersion> versions(@PathVariable String id, @AuthenticationPrincipal Identity user) {
        return pdfs.versions(id, user);
    }

    @GetMapping("/{id}/versions/{versionId}/download")
    public Map<String, URI> downloadVersion(@PathVariable String id, @PathVariable String versionId,
                                          @AuthenticationPrincipal Identity user) {
        return Map.of("url", pdfs.downloadVersion(id, versionId, user));
    }
}
