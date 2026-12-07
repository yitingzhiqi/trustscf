package io.github.yitingzhiqi.trustscf.spike.vm.cloud;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** Proves Spring Cloud + Nacos discovery/config start on JDK 25. */
@SpringBootApplication
public class VmCloudApplication {

    public static void main(String[] args) {
        SpringApplication.run(VmCloudApplication.class, args);
    }
}
