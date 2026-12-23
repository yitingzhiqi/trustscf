package io.github.yitingzhiqi.trustscf.mcp;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

/** Refuses every MCP request without a well-formed caller with 401, before the protocol layer sees it. */
class CallerFilter extends OncePerRequestFilter {

    private final HandlerExceptionResolver errors;

    CallerFilter(HandlerExceptionResolver errors) {
        this.errors = errors;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (Caller.isValid(request.getHeader(Caller.ID_HEADER), request.getHeader(Caller.ROLES_HEADER))) {
            chain.doFilter(request, response);
        } else {
            errors.resolveException(request, response, null, new BusinessException(CommonErrorCode.UNAUTHORIZED));
        }
    }
}
