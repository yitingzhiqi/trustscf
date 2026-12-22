package io.github.yitingzhiqi.trustscf.demo;

import io.github.yitingzhiqi.trustscf.demo.fisco.FiscoTool;
import io.github.yitingzhiqi.trustscf.keydemo.KeyRotationDemo;
import io.github.yitingzhiqi.trustscf.p1demo.P1Demo;
import io.github.yitingzhiqi.trustscf.p2demo.P2Demo;
import io.github.yitingzhiqi.trustscf.p3demo.P3Demo;
import io.github.yitingzhiqi.trustscf.p4demo.P4Demo;
import java.util.Arrays;

/**
 * Entry point of the demo jar: {@code java -jar demo.jar p2 ...} runs the P2 driver (T208), {@code p3 ...} the
 * P3 driver (T307), and {@code p4 ...} the P4 driver (T408), {@code key-rotation ...} the
 * model key rotation demo (T619). Other arguments go to the P1 driver (T109).
 */
public final class DemoMain {

    private DemoMain() {
    }

    public static void main(String[] args) {
        if (args.length > 0 && "p2".equals(args[0])) {
            P2Demo.main(Arrays.copyOfRange(args, 1, args.length));
        } else if (args.length > 0 && "p3".equals(args[0])) {
            P3Demo.main(Arrays.copyOfRange(args, 1, args.length));
        } else if (args.length > 0 && "p4".equals(args[0])) {
            P4Demo.main(Arrays.copyOfRange(args, 1, args.length));
        } else if (args.length > 0 && "key-rotation".equals(args[0])) {
            KeyRotationDemo.main(Arrays.copyOfRange(args, 1, args.length));
        } else if (args.length > 0 && args[0].startsWith("fisco-")) {
            FiscoTool.main(args);
        } else {
            P1Demo.main(args);
        }
    }
}
