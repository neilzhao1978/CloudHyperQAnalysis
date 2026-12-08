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
@RequestMapping("/api/szy")
public class SzyController {
    private final SzyService szy;

    public SzyController(SzyService szy) {
        this.szy = szy;
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<JobService.JobView> submit(@RequestParam(required = false) String orgId,
                                                     @RequestPart("file") MultipartFile file,
                                                     @AuthenticationPrincipal Identity user) throws IOException {
        var result = szy.submit(user, orgId, file);
        return ResponseEntity.accepted().location(URI.create("/api/jobs/" + result.job().id())).body(result);
    }
}
