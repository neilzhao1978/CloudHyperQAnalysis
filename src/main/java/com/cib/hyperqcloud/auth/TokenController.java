package com.cib.hyperqcloud.auth;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/tokens")
public class TokenController {
    private final AuthService auth;

    public TokenController(AuthService auth) { this.auth = auth; }

    @GetMapping
    public List<AuthService.TokenView> list() { return auth.list(); }

    @PostMapping
    public ResponseEntity<AuthService.TokenView> issue(@Valid @RequestBody IssueRequest request) {
        var token = auth.issue(request.username(), request.expiresAt(), request.orgId(), request.organizationName());
        return ResponseEntity.created(URI.create("/api/tokens/" + token.id())).body(token);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> revoke(@PathVariable String id) {
        auth.revoke(id);
        return ResponseEntity.noContent().build();
    }

    public record IssueRequest(@NotBlank @Pattern(regexp = "[A-Za-z0-9._-]{1,100}") String username,
                               Instant expiresAt, String orgId, String organizationName) { }
}
