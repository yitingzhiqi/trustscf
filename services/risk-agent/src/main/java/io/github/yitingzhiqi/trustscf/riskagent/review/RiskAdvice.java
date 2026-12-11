package io.github.yitingzhiqi.trustscf.riskagent.review;

import java.util.List;

/**
 * The agent's structured advice on one financing (T303). It is a proposal for a person, never an action: only a
 * {@code FUNDER} confirming it on {@code POST /api/risk-agent/proposals/{id}/decision} changes anything.
 *
 * @param recommendation what the agent advises, after {@link AdviceParser} checked it; {@link Recommendation#MANUAL_REVIEW}
 *                       whenever the advice could not be trusted as given
 * @param riskLevel      the agent's risk level; {@code null} when the answer could not be read
 * @param summary        one-paragraph conclusion, in Chinese
 * @param reasons        the reasons, most important first
 * @param evidence       every fact the advice rests on, each tied to a tool call of the same run
 * @param downgrade      why the recommendation was turned into {@code MANUAL_REVIEW}; {@code null} when it was not
 */
public record RiskAdvice(Recommendation recommendation, RiskLevel riskLevel, String summary, List<String> reasons,
        List<Evidence> evidence, Downgrade downgrade) {

    public RiskAdvice {
        reasons = List.copyOf(reasons);
        evidence = List.copyOf(evidence);
    }

    public enum Recommendation {
        APPROVE, REJECT,
        /** The agent cannot decide, or its advice failed a check: a person must look at the facts themselves. */
        MANUAL_REVIEW
    }

    public enum RiskLevel {
        LOW, MEDIUM, HIGH
    }

    /** Why a recommendation the model gave was not kept. */
    public enum Downgrade {
        /** The run hit the turn limit before the model answered. */
        TURN_LIMIT,
        /** The answer was not the JSON object the instructions ask for, or a field was out of range. */
        UNREADABLE,
        /** The model recommended approval or rejection without evidence it actually read. */
        UNVERIFIED_EVIDENCE
    }

    /**
     * One cited fact.
     *
     * @param tool     the tool whose result holds the fact
     * @param field    the field of that result, as the model names it (e.g. {@code excursionWindows})
     * @param value    the value the model read there
     * @param verified true when a successful call of {@code tool} in this run returned a result containing both
     *                 the field name and the value; false means the model may have made it up
     */
    public record Evidence(String tool, String field, String value, boolean verified) {
    }
}
