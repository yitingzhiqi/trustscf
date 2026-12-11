package io.github.yitingzhiqi.trustscf.devicesim;

import io.github.yitingzhiqi.trustscf.iot.api.TelemetryReading;
import java.time.Instant;
import java.util.SplittableRandom;

/**
 * Synthetic readings for one device: a refrigerated truck in southern China carrying fruit that
 * should stay at 2-8 degrees Celsius, with rare door-open excursions above 8 degrees. Same model
 * as tools/iot-datagen. Deterministic for a given seed and device index, apart from timestamps.
 */
public final class ReadingGenerator {

    public static final double TARGET_TEMP_LOW = 2.0;
    public static final double TARGET_TEMP_HIGH = 8.0;
    private static final double EXCURSION_RATE = 0.002;

    private final String deviceId;
    private final String batchId;
    private final SplittableRandom random;
    private final double baseTemp;
    private final double baseHumidity;
    private final double dLat;
    private final double dLon;
    private double lat;
    private double lon;
    private double battery;
    private int excursionLeft;

    public ReadingGenerator(String deviceId, String batchId, long seed, int deviceIndex) {
        this.deviceId = deviceId;
        this.batchId = batchId;
        this.random = new SplittableRandom(seed * 1_000_003L + deviceIndex);
        this.baseTemp = uniform(3.0, 6.0);
        this.baseHumidity = uniform(80.0, 92.0);
        this.lat = uniform(21.5, 25.5);
        this.lon = uniform(108.0, 116.0);
        this.dLat = uniform(-0.0004, 0.0004);
        this.dLon = uniform(-0.0004, 0.0004);
        this.battery = uniform(70.0, 100.0);
    }

    public TelemetryReading next(long seq, Instant ts) {
        return next(seq, ts, false);
    }

    TelemetryReading next(long seq, Instant ts, boolean transportEnd) {
        if (excursionLeft == 0 && random.nextDouble() < EXCURSION_RATE) {
            excursionLeft = 10 + random.nextInt(31);
        }
        double temperature = baseTemp + gaussian(0.3);
        if (excursionLeft > 0) {
            temperature = TARGET_TEMP_HIGH + 1.0 + random.nextDouble() * 4.0;
            excursionLeft--;
        }
        double humidity = Math.clamp(baseHumidity + gaussian(1.5), 0.0, 100.0);
        lat += dLat;
        lon += dLon;
        battery = Math.max(0.0, battery - 0.001);
        return new TelemetryReading(deviceId, batchId, seq, ts,
                round(temperature, 2), round(humidity, 1), round(lat, 6), round(lon, 6), round(battery, 2),
                transportEnd ? Boolean.TRUE : null);
    }

    private double uniform(double low, double high) {
        return low + random.nextDouble() * (high - low);
    }

    private double gaussian(double sigma) {
        // Box-Muller, so the stream depends only on SplittableRandom.
        double u1 = 1.0 - random.nextDouble();
        double u2 = random.nextDouble();
        return sigma * Math.sqrt(-2.0 * Math.log(u1)) * Math.cos(2 * Math.PI * u2);
    }

    private static double round(double value, int digits) {
        double scale = Math.pow(10, digits);
        return Math.round(value * scale) / scale;
    }
}
