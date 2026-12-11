package io.github.yitingzhiqi.trustscf.demo;

import io.github.yitingzhiqi.trustscf.p1demo.P1Demo;
import io.github.yitingzhiqi.trustscf.p2demo.P2Demo;
import io.github.yitingzhiqi.trustscf.p3demo.P3Demo;
import java.util.Arrays;

/**
 * Entry point of the demo jar: {@code java -jar demo.jar p2 ...} runs the P2 driver (T208), {@code p3 ...} the
 * P3 driver (T307), anything else the P1 driver (T109), so {@code run-p1-demo.sh} keeps calling the jar as before.
 */
public final class DemoMain {

    private DemoMain() {
    }

    public static void main(String[] args) {
        if (args.length > 0 && "p2".equals(args[0])) {
            P2Demo.main(Arrays.copyOfRange(args, 1, args.length));
        } else if (args.length > 0 && "p3".equals(args[0])) {
            P3Demo.main(Arrays.copyOfRange(args, 1, args.length));
        } else {
            P1Demo.main(args);
        }
    }
}
