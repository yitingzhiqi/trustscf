package io.github.yitingzhiqi.trustscf.spike.libs.messaging;

/** The business action behind the consumer. Throwing means "not done": the event is retried. */
public interface ReceivableEventProcessor {

    void process(ReceivableEvent event);
}
