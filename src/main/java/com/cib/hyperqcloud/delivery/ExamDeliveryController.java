package com.cib.hyperqcloud.delivery;

import com.cib.hyperqcloud.ApiException;
import com.cib.hyperqcloud.auth.AuthService;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/deliveries")
public class ExamDeliveryController {
    private final ExamDeliveryRepository deliveries;
    private final ExamDeliveryWorker worker;
    private final ExamRedeliveryService redelivery;

    public ExamDeliveryController(ExamDeliveryRepository deliveries, ExamDeliveryWorker worker, ExamRedeliveryService redelivery) {
        this.deliveries = deliveries;
        this.worker = worker;
        this.redelivery = redelivery;
    }

    @PostMapping("/{deliveryId}/redeliver")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public ExamRedeliveryService.Request redeliver(@PathVariable String deliveryId,
                                                  @AuthenticationPrincipal AuthService.Identity user) {
        return redelivery.request(deliveryId, user.username());
    }

    @GetMapping
    public Overview overview() {
        return new Overview(worker.enabled(), worker.endpointDescription(), deliveries.countWaiting(),
                deliveries.countRetrying(), deliveries.recent(20));
    }

    @GetMapping("/history")
    @Transactional(readOnly = true)
    public History history(@RequestParam(defaultValue = "0") int page,
                           @RequestParam(defaultValue = "20") int size) {
        if (page < 0) throw new ApiException(HttpStatus.BAD_REQUEST, "Delivery page must be zero or greater.");
        if (size < 1 || size > 100) throw new ApiException(HttpStatus.BAD_REQUEST, "Page size must be between 1 and 100.");
        return new History(worker.enabled(), worker.endpointDescription(), deliveries.countWaiting(),
                deliveries.countRetrying(), deliveries.page(page, size), page, size, deliveries.countHistory());
    }

    public record Overview(boolean enabled, String endpoint, long waiting, long retrying,
                           List<ExamDeliveryRepository.DeliveryRecord> recent) { }
    public record History(boolean enabled, String endpoint, long waiting, long retrying,
                          List<ExamDeliveryRepository.DeliveryRecord> items, int page, int pageSize, long total) { }
}
