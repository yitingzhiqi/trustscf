package io.github.yitingzhiqi.trustscf.demo.fisco;

public enum ChainMode {
    MEMORY, FISCO;

    public static ChainMode parse(String value) {
        if (value == null || "memory".equals(value)) {
            return MEMORY;
        }
        if ("fisco".equals(value)) {
            return FISCO;
        }
        throw new IllegalArgumentException("CHAIN must be memory or fisco");
    }
}
