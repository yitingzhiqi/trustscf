package io.github.yitingzhiqi.trustscf.spike.libs.messaging;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.stereotype.Component;

/** Spike stand-in for the real business action: remembers what it processed. */
@Component
public class RecordingReceivableEventProcessor implements ReceivableEventProcessor {

    private final List<ReceivableEvent> processed = new CopyOnWriteArrayList<>();

    @Override
    public void process(ReceivableEvent event) {
        processed.add(event);
    }

    public List<ReceivableEvent> processed() {
        return List.copyOf(processed);
    }
}
