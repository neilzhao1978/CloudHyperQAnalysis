package com.cib.workflow.jobs;

import com.cib.workflow.auth.AuthService;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/exams")
public class ExamController {
    private final JobService jobs;

    public ExamController(JobService jobs) { this.jobs = jobs; }

    @GetMapping
    public List<JobRepository.Exam> list(@AuthenticationPrincipal AuthService.Identity user) {
        return jobs.exams(user);
    }

    @GetMapping("/recent")
    public List<JobService.ExamView> recent(@AuthenticationPrincipal AuthService.Identity user) {
        return jobs.recentExams(user);
    }

    @GetMapping("/history")
    public JobService.ExamPage history(@AuthenticationPrincipal AuthService.Identity user,
                                      @RequestParam(defaultValue = "0") int page,
                                      @RequestParam(defaultValue = "20") int size) {
        return jobs.examHistory(user, page, size);
    }
}
