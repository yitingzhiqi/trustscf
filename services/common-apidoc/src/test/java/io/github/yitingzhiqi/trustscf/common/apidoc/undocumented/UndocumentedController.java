package io.github.yitingzhiqi.trustscf.common.apidoc.undocumented;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class UndocumentedController {

    @GetMapping("/api/undocumented")
    String get() {
        return "";
    }
}
