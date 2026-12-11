package io.github.yitingzhiqi.trustscf.riskagent.tool;

import io.github.yitingzhiqi.trustscf.common.ai.AgentToolException;
import io.github.yitingzhiqi.trustscf.riskagent.scf.ScfCoreApi;
import java.util.regex.Pattern;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * Read-only tools over scf-core. T301 has one, enough to prove the loop end to end; T302 adds orders,
 * financings and the other services.
 *
 * <p>Failures become {@link AgentToolException} with a short text the model may read and act on ("not
 * found", "try later"); scf-core's addresses and response bodies never reach the model.
 */
@Component
public class ScfCoreTools implements RiskTool {

    /** scf-core ids are 64-bit snowflake numbers; anything else is the model's mistake, not a lookup. */
    private static final Pattern ID = Pattern.compile("[1-9][0-9]{0,18}");

    private final ScfCoreApi scf;

    public ScfCoreTools(ScfCoreApi scf) {
        this.scf = scf;
    }

    @Tool(name = "getReceivable", description = "按应收账款 id 查询一笔应收：编号、对应订单、债权人（供应商）、"
            + "债务人（买方）、金额、币种、到期日和状态（CREATED 待确权、CONFIRMED 已确权、FINANCING_REQUESTED 已申请融资、"
            + "FINANCED 已融资、SETTLED 已结清、CANCELLED 已取消）。")
    @ToolAccess(AccessLevel.READ_ONLY)
    public ScfCoreApi.ReceivableView getReceivable(
            @ToolParam(description = "应收账款 id，十进制数字字符串，例如 \"712345678901234567\"") String receivableId) {
        if (receivableId == null || !ID.matcher(receivableId.trim()).matches()) {
            throw new AgentToolException("receivableId must be a decimal number string");
        }
        String id = receivableId.trim();
        try {
            ScfCoreApi.ReceivableView view = scf.receivable(id);
            if (view == null) {
                throw new AgentToolException("scf-core is temporarily unavailable; try later");
            }
            return view;
        } catch (RestClientResponseException e) {
            throw switch (e.getStatusCode().value()) {
                case 404 -> new AgentToolException("receivable " + id + " not found", e);
                case 401, 403 -> new AgentToolException("the risk agent may not read receivable " + id, e);
                default -> new AgentToolException("scf-core is temporarily unavailable; try later", e);
            };
        } catch (RestClientException e) {
            throw new AgentToolException("scf-core is temporarily unavailable; try later", e);
        }
    }
}
