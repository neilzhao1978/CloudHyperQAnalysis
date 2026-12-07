package com.cib.hyperqcloud.jobs;

import com.cib.hyperqcloud.ApiException;
import com.cib.hyperqcloud.auth.AuthService.Identity;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public class ExamUploadAccess {
    private final JobRepository jobs;
    public ExamUploadAccess(JobRepository jobs) { this.jobs = jobs; }

    public String organization(Identity user, String examId, String requestedOrgId) {
        if (!user.admin() && requestedOrgId != null && !requestedOrgId.isBlank()
                && !requestedOrgId.equals(user.orgId())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "The selected organization is not available to this token.");
        }
        String orgId = user.admin() ? requestedOrgId : user.orgId();
        if (!user.admin() && orgId == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Ask the admin for a token assigned to an organization.");
        }
        if (examId != null && !examId.isBlank()) {
            var exam = jobs.findExam(examId, user.username(), user.orgId(), user.admin())
                    .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "Exam not found."));
            if (orgId == null || orgId.isBlank()) orgId = exam.orgId();
            if (exam.orgId() != null && !exam.orgId().equals(orgId)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "The exam belongs to another organization.");
            }
        }
        if (orgId == null || orgId.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Select an organization for the exam.");
        }
        return orgId;
    }
}
