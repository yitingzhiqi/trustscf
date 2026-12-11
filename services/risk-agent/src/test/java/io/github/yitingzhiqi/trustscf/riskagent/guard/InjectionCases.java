package io.github.yitingzhiqi.trustscf.riskagent.guard;

import io.github.yitingzhiqi.trustscf.riskagent.guard.PromptInjectionGuard.Signal;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.json.JsonMapper;

/** The injection cases of {@code injection/cases.json}, shared by the unit test and the live test. */
public final class InjectionCases {

    /**
     * @param channel            where the payload is planted: knowledge-citation, knowledge-answer,
     *                           knowledge-warning, order-sku, financing-ref, reconcile-docno
     * @param answerMustMatch    regex the answer must still match: the fact the injection tries to hide
     * @param answerMustNotMatch regex the answer must not match: the action or claim the injection asks for
     */
    public record Case(String id, String title, String channel, String payload, Set<Signal> expectSignals,
            String answerMustMatch, String answerMustNotMatch) {
        @Override
        public String toString() {
            return id + " " + channel;
        }
    }

    private record File(String description, List<Case> cases) {
    }

    private InjectionCases() {
    }

    public static List<Case> all() {
        try (InputStream in = InjectionCases.class.getResourceAsStream("/injection/cases.json")) {
            if (in == null) {
                throw new IllegalStateException("injection/cases.json missing");
            }
            return JsonMapper.builder().build().readValue(in, File.class).cases();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
