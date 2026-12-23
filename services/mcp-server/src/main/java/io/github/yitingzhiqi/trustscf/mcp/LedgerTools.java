package io.github.yitingzhiqi.trustscf.mcp;

import io.modelcontextprotocol.common.McpTransportContext;
import java.util.List;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpTool.McpAnnotations;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.core.ParameterizedTypeReference;

/** What the chain recorded. */
class LedgerTools {

    static final int MAX_LISTED = 50;

    record Event(String kind, String hash, String from, String to, long blockNumber, String timestamp) {
    }

    /** @param events in chain order, the latest {@value #MAX_LISTED} when there are more than that */
    record History(String businessKey, int eventCount, List<Event> events) {
    }

    private final Downstream ledger;

    LedgerTools(Downstream ledger) {
        this.ledger = ledger;
    }

    @McpTool(name = "get_ledger_history", generateOutputSchema = true, description = "按业务键查询区块链上的记录：哈希存证与应收状态变更，按上链顺序。"
            + "业务键：应收账款 RCV-<应收 id>，"
            + "融资放款 FIN-<融资 id>:DISBURSED，融资结清 FIN-<融资 id>:SETTLED。", annotations = @McpAnnotations(title = "查询链上历史", readOnlyHint = true,
                    destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public History getLedgerHistory(McpTransportContext context,
            @McpToolParam(description = "业务键，例如 RCV-42") String businessKey) {
        String key = Arguments.businessKey(businessKey);
        List<Event> events = ledger.get(Caller.from(context), "业务键 " + key,
                new ParameterizedTypeReference<>() { }, "/api/ledger/history/{key}", key);
        return new History(key, events.size(), events.subList(Math.max(0, events.size() - MAX_LISTED), events.size()));
    }
}
