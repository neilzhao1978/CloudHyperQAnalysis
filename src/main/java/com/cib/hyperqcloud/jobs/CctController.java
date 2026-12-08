package com.cib.hyperqcloud.jobs;

import com.cib.hyperqcloud.auth.AuthService.Identity;
import java.io.IOException;
import java.net.URI;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/cct")
public class CctController {
    private final CctService cct;

    public CctController(CctService cct) {
        this.cct = cct;
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<JobService.JobView> submit(@RequestParam(required = false) String orgId,
                                                     @RequestPart("file") MultipartFile file,
                                                     @AuthenticationPrincipal Identity user) throws IOException {
        var result = cct.submit(user, orgId, file);
        return ResponseEntity.accepted().location(URI.create("/api/jobs/" + result.job().id())).body(result);
    }
}
