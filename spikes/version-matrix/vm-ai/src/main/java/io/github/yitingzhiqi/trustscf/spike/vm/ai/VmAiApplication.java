package io.github.yitingzhiqi.trustscf.spike.vm.ai;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** Proves Spring AI 2 auto-configuration and ChatClient work on JDK 25. */
@SpringBootApplication
public class VmAiApplication {

    public static void main(String[] args) {
        SpringApplication.run(VmAiApplication.class, args);
    }
}
