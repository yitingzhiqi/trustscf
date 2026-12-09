package io.github.yitingzhiqi.trustscf.demo;

import io.github.yitingzhiqi.trustscf.common.idempotency.Idempotent;
import io.github.yitingzhiqi.trustscf.common.idempotency.IdempotencyInterceptor;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/demo/orders")
class DemoOrderController {

    private static final Logger log = LoggerFactory.getLogger(DemoOrderController.class);

    record CreateOrder(@NotBlank @Size(max = 64) String sku, @Min(1) @Max(10_000) int quantity) {
    }

    private final DemoOrderService orders;

    DemoOrderController(DemoOrderService orders) {
        this.orders = orders;
    }

    /** Fast path: the interceptor rejects duplicates in Redis before this method runs. */
    @Idempotent(scope = DemoOrderService.CREATE_SCOPE)
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Long> create(@RequestHeader(IdempotencyInterceptor.HEADER) String idempotencyKey,
            @Valid @RequestBody CreateOrder request) {
        long id = orders.create(idempotencyKey, request.sku(), request.quantity());
        log.info("Created demo order {} for sku {}", id, request.sku());
        return Map.of("id", id);
    }

    @GetMapping("/{id}")
    DemoOrder get(@PathVariable long id) {
        return orders.find(id);
    }
}
