package io.github.yitingzhiqi.trustscf.spike.vm.web;

import org.springframework.boot.SpringBootVersion;
import org.springframework.core.SpringVersion;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Reports which runtime actually served the request, so tests can assert on it. */
@RestController
class RuntimeInfoController {

    record RuntimeInfo(String javaVersion, String springBootVersion, String springVersion, boolean virtualThread) {
    }

    @GetMapping("/api/runtime")
    RuntimeInfo runtime() {
        return new RuntimeInfo(
                Runtime.version().toString(),
                SpringBootVersion.getVersion(),
                SpringVersion.getVersion(),
                Thread.currentThread().isVirtual());
    }
}
