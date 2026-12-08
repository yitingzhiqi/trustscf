package io.github.yitingzhiqi.trustscf.spike.vm.cloud;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Echoes a value that, in the integration test, comes from Nacos config. */
@RestController
class GreetingController {

    private final String greeting;

    GreetingController(@Value("${trustscf.greeting:local-default}") String greeting) {
        this.greeting = greeting;
    }

    @GetMapping("/api/greeting")
    String greeting() {
        return greeting;
    }
}
