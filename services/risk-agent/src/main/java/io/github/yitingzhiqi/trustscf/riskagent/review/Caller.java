package io.github.yitingzhiqi.trustscf.riskagent.review;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The person calling, as gateway-edge vouched for them ({@code X-Caller-Id}, {@code X-Caller-Roles}; ADR-0010,
 * T112). risk-agent is not reachable from the internet except through the gateway, which overwrites both headers.
 *
 * @param id    the JWT subject
 * @param roles the role names, as sent
 */
public record Caller(String id, Set<String> roles) {

    public static final String ID_HEADER = "X-Caller-Id";
    public static final String ROLES_HEADER = "X-Caller-Roles";
    static final String FUNDER = "FUNDER";
    private static final String OPERATOR = "OPERATOR";

    /** Same alphabet as the gateway's {@code sub} and scf-core's {@code Caller}. */
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9:._-]{1,64}");

    public Caller {
        roles = Set.copyOf(roles);
    }

    /** @throws BusinessException 401 when the id is missing or malformed: the request bypassed the gateway */
    public static Caller of(String idHeader, String rolesHeader) {
        if (idHeader == null || !ID.matcher(idHeader).matches()) {
            throw new BusinessException(CommonErrorCode.UNAUTHORIZED);
        }
        Set<String> roles = new LinkedHashSet<>();
        if (rolesHeader != null) {
            for (String role : rolesHeader.split(",")) {
                if (!role.isBlank()) {
                    roles.add(role.trim());
                }
            }
        }
        return new Caller(idHeader, roles);
    }

    /**
     * Only a funder may run the agent or ask for, read or decide a proposal: they are the ones who approve
     * financings, and the agent reads every party's data as {@code RISK_AGENT}, so a buyer or supplier must not
     * be able to ask it about records scf-core would not show them.
     */
    public Caller requireFunder() {
        if (!roles.contains(FUNDER)) {
            throw new BusinessException(CommonErrorCode.FORBIDDEN);
        }
        return this;
    }

    /** Audit reports are for whoever runs the platform (T618), the same role that handles failed messages (T615). */
    public Caller requireOperator() {
        if (!roles.contains(OPERATOR)) {
            throw new BusinessException(CommonErrorCode.FORBIDDEN);
        }
        return this;
    }

    /** The roles header to forward, in a stable order. */
    String rolesHeader() {
        return String.join(",", roles.stream().sorted().toList());
    }
}
