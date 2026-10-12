CREATE TABLE organization (
    id CHAR(36) PRIMARY KEY,
    name VARCHAR(150) NOT NULL UNIQUE
);

ALTER TABLE api_token ADD COLUMN org_id CHAR(36) NULL;
ALTER TABLE api_token ADD CONSTRAINT fk_api_token_organization
    FOREIGN KEY (org_id) REFERENCES organization(id);
CREATE INDEX idx_token_org ON api_token(org_id);
