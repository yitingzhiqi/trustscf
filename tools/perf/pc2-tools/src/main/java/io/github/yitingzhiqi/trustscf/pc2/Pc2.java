package io.github.yitingzhiqi.trustscf.pc2;

import java.nio.file.Path;
import java.util.Arrays;

import tools.jackson.databind.json.JsonMapper;

public final class Pc2 {
    static final JsonMapper JSON = JsonMapper.builder().build();

    private Pc2() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            throw new IllegalArgumentException("Expected stub, probe, summarize, observe-s1, coordinator, ready or reset");
        }
        switch (args[0]) {
            case "stub" -> Stub.start(Integer.parseInt(args[1]));
            case "coordinator" -> Coordinator.start(Integer.parseInt(args[1]));
            case "probe" -> Probe.run(args);
            case "observe-s1" -> {
                var round = Path.of(args[1]);
                boolean hasDrops = S1Metrics.recordDrops(round, Double.parseDouble(args[3]));
                S1Metrics.scrape(args[2], round.resolveSibling("iot-ingest-metrics.txt"));
                if (!hasDrops) {
                    System.err.println("Missing or invalid EMQX queue-full counter for " + round);
                    System.exit(3);
                }
            }
            case "ready" -> HttpTool.waitFor(Arrays.asList(args).subList(1, args.length));
            case "reset" -> HttpTool.reset(args[1]);
            case "summarize" -> {
                var rounds = Arrays.stream(args).skip(3).map(Path::of).toList();
                if (!Report.write(Path.of(args[1]), Double.parseDouble(args[2]), rounds)) {
                    System.exit(2);
                }
            }
            default -> throw new IllegalArgumentException("Unknown command: " + args[0]);
        }
    }
}
