package io.github.yitingzhiqi.trustscf.knowledge.web;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import java.util.Arrays;
import java.util.regex.Pattern;

/**
 * A caller who may rebuild and switch the index: holds {@code OPERATOR} in the JWT roles that gateway-edge verified
 * and forwarded (ADR-0010, ADR-0041). A controller method that takes one cannot run for anybody else.
 *
 * @param id the caller id, recorded with every action
 */
public record Operator(String id) {

    static final String ID_HEADER = "X-Caller-Id";
    static final String ROLES_HEADER = "X-Caller-Roles";
    private static final String ROLE = "OPERATOR";

    /** Same alphabet as the gateway's {@code sub}. */
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9:._-]{1,64}");

    static Operator of(String idHeader, String rolesHeader) {
        if (idHeader == null || !ID.matcher(idHeader).matches()) {
            throw new BusinessException(CommonErrorCode.UNAUTHORIZED);
        }
        if (rolesHeader == null || Arrays.stream(rolesHeader.split(",")).map(String::trim).noneMatch(ROLE::equals)) {
            throw new BusinessException(CommonErrorCode.FORBIDDEN);
        }
        return new Operator(idHeader);
    }
}
