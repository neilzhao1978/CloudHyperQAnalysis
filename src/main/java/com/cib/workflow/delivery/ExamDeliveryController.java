package com.cib.workflow.delivery;

import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/deliveries")
public class ExamDeliveryController {
    private final ExamDeliveryRepository deliveries;
    private final ExamDeliveryWorker worker;

    public ExamDeliveryController(ExamDeliveryRepository deliveries, ExamDeliveryWorker worker) {
        this.deliveries = deliveries;
        this.worker = worker;
    }

    @GetMapping
    public Overview overview() {
        return new Overview(worker.enabled(), worker.endpointDescription(), deliveries.countWaiting(),
                deliveries.countRetrying(), deliveries.recent(20));
    }

    public record Overview(boolean enabled, String endpoint, long waiting, long retrying,
                           List<ExamDeliveryRepository.DeliveryRecord> recent) { }
}
