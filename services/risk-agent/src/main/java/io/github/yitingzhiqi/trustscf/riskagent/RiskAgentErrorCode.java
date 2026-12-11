package io.github.yitingzhiqi.trustscf.riskagent;

import io.github.yitingzhiqi.trustscf.common.core.error.ErrorCode;

/** Error codes of risk-agent. Clients branch on {@link #code()}; never change the meaning of a released code. */
public enum RiskAgentErrorCode implements ErrorCode {

    /** The model could not be reached or answered with something unusable; nothing is made up instead. */
    MODEL_UNAVAILABLE(503, "The agent model could not be reached; retry later");

    private final int httpStatus;
    private final String defaultMessage;

    RiskAgentErrorCode(int httpStatus, String defaultMessage) {
        this.httpStatus = httpStatus;
        this.defaultMessage = defaultMessage;
    }

    @Override
    public String code() {
        return "RISK_AGENT." + name();
    }

    @Override
    public int httpStatus() {
        return httpStatus;
    }

    @Override
    public String defaultMessage() {
        return defaultMessage;
    }
}
