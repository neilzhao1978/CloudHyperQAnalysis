ALTER TABLE exam ADD COLUMN org_id CHAR(36) NULL;
ALTER TABLE exam ADD CONSTRAINT fk_exam_organization
    FOREIGN KEY (org_id) REFERENCES organization(id);
CREATE INDEX idx_exam_org ON exam(org_id, created_at);
