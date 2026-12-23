package io.github.yitingzhiqi.trustscf.common.apidoc.sample;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/sample")
public class SampleController {

    record View(String id) {
    }

    @Operation(summary = "Update a sample")
    @ApiResponse(responseCode = "200", description = "Updated")
    @ApiResponse(responseCode = "404", description = "No such sample")
    @PostMapping("/{id}")
    View update(@RequestHeader("X-Caller-Id") String caller,
            @RequestHeader(name = "Idempotency-Key", required = false) String key, @PathVariable String id) {
        return new View(id);
    }

    @GetMapping("/internal/{id}")
    View internal(@PathVariable String id) {
        return new View(id);
    }
}
