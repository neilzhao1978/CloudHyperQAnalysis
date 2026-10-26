ALTER TABLE api_token DROP FOREIGN KEY fk_api_token_organization;
ALTER TABLE api_token ADD CONSTRAINT fk_api_token_organization
    FOREIGN KEY (org_id) REFERENCES organization(id) ON UPDATE CASCADE;

ALTER TABLE exam DROP FOREIGN KEY fk_exam_organization;
ALTER TABLE exam ADD CONSTRAINT fk_exam_organization
    FOREIGN KEY (org_id) REFERENCES organization(id) ON UPDATE CASCADE;
