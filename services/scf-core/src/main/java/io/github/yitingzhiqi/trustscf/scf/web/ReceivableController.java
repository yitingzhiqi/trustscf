package io.github.yitingzhiqi.trustscf.scf.web;

import io.github.yitingzhiqi.trustscf.scf.receivable.ReceivableService;
import io.github.yitingzhiqi.trustscf.scf.web.ScfViews.ReceivableView;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Receivable state changes. Same request id rules as {@link OrderController}. */
@RestController
@RequestMapping("/api/scf/receivables")
class ReceivableController {

    private final ReceivableService receivables;

    ReceivableController(ReceivableService receivables) {
        this.receivables = receivables;
    }

    @GetMapping("/{id}")
    ReceivableView get(@PathVariable long id) {
        return ReceivableView.of(receivables.find(id));
    }

    /** The debtor confirms the receivable (确权). */
    @PostMapping("/{id}/confirmation")
    ResponseEntity<ReceivableView> confirm(@RequestHeader(OrderController.REQUEST_ID) String requestId,
            @PathVariable long id) {
        var result = receivables.confirm(requestId, id);
        return OrderController.respond(result, HttpStatus.OK, ReceivableView.of(receivables.find(result.id())));
    }

    @PostMapping("/{id}/cancellation")
    ResponseEntity<ReceivableView> cancel(@RequestHeader(OrderController.REQUEST_ID) String requestId,
            @PathVariable long id) {
        var result = receivables.cancel(requestId, id);
        return OrderController.respond(result, HttpStatus.OK, ReceivableView.of(receivables.find(result.id())));
    }
}
