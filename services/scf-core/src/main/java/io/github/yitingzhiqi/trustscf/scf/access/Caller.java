package io.github.yitingzhiqi.trustscf.scf.access;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import java.util.EnumSet;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Who is calling, as the gateway vouched for it: the JWT subject ({@code X-Caller-Id}) and the
 * roles scf-core knows from the {@code roles} claim ({@code X-Caller-Roles}). scf-core is not
 * reachable from the internet (ADR-005), so these headers are trusted as they are.
 *
 * @param id    the caller id, compared verbatim with the party ids on orders and receivables
 * @param roles the known roles, possibly empty
 */
public record Caller(String id, Set<Role> roles) {

    public static final String ID_HEADER = "X-Caller-Id";
    public static final String ROLES_HEADER = "X-Caller-Roles";

    /** Same alphabet as the gateway's {@code sub}; covers every party id ({@code OrderController.PARTY_ID}). */
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9:._-]{1,64}");

    public Caller {
        roles = roles.isEmpty() ? Set.of() : Set.copyOf(EnumSet.copyOf(roles));
    }

    /**
     * Parses the two headers.
     *
     * @throws BusinessException {@link CommonErrorCode#UNAUTHORIZED} when the caller id is missing or
     *     malformed: the request did not come through the gateway
     */
    public static Caller of(String idHeader, String rolesHeader) {
        if (idHeader == null || !ID.matcher(idHeader).matches()) {
            throw new BusinessException(CommonErrorCode.UNAUTHORIZED);
        }
        var roles = EnumSet.noneOf(Role.class);
        if (rolesHeader != null) {
            for (String name : rolesHeader.split(",")) {
                for (Role role : Role.values()) {
                    if (role.name().equals(name.trim())) {
                        roles.add(role);
                    }
                }
            }
        }
        return new Caller(idHeader, roles);
    }

    public boolean has(Role role) {
        return roles.contains(role);
    }

    /** True when the caller holds {@code role} and is the party {@code partyId} named on the record. */
    public boolean is(Role role, String partyId) {
        return has(role) && id.equals(partyId);
    }
}
