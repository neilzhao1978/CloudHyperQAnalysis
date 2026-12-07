package com.cib.hyperqcloud.auth;

import java.util.List;
import java.net.URI;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/organizations")
public class OrganizationController {
    private final OrganizationService organizations;

    public OrganizationController(OrganizationService organizations) { this.organizations = organizations; }

    @GetMapping
    public List<OrganizationService.Organization> list() { return organizations.list(); }

    @GetMapping("/{id}")
    public OrganizationService.Organization get(@PathVariable String id) { return organizations.get(id); }

    @PostMapping
    public ResponseEntity<OrganizationService.Organization> create(@RequestBody OrganizationRequest request) {
        var organization = organizations.create(request.id(), request.name());
        return ResponseEntity.created(URI.create("/api/organizations/" + organization.id())).body(organization);
    }

    @PutMapping("/{id}")
    public OrganizationService.Organization update(@PathVariable String id, @RequestBody OrganizationRequest request) {
        return organizations.update(id, request.id(), request.name());
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable String id) {
        organizations.delete(id);
        return ResponseEntity.noContent().build();
    }

    public record OrganizationRequest(String id, String name) { }
}
