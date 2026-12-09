package io.github.yitingzhiqi.trustscf.flink.iot;

import java.io.Serializable;

/** Serializable recipe for a client that is created on the task manager in {@code open()}. */
@FunctionalInterface
public interface ClientFactory<T> extends Serializable {
    T create();
}
