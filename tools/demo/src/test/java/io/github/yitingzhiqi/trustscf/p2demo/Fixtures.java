package io.github.yitingzhiqi.trustscf.p2demo;

import io.github.yitingzhiqi.trustscf.p1demo.Api;
import tools.jackson.databind.JsonNode;

/** A doc-datagen manifest cut down to what the story reads (the same shape, seed-42 values). */
final class Fixtures {

    static final String MANIFEST = """
            {"documents":[
              {"docId":"contract-purchase-0001","version":1,"type":"CONTRACT","title":"冷链水果采购合同（芒果，第 1 号）",
               "facts":[{"key":"unit_price","value":"68900 元/吨"},{"key":"temperature_excursion","value":"15 分钟"}]},
              {"docId":"contract-purchase-0002","version":1,"type":"CONTRACT","title":"冷链水果采购合同（蓝莓，第 2 号）",
               "facts":[{"key":"unit_price","value":"51200 元/吨"}]},
              {"docId":"policy-cold-chain-0001","version":1,"type":"POLICY","title":"冷链温控与异常处置规定（2026 版）",
               "facts":[{"key":"max_alarm_minutes","value":"20 分钟"}]},
              {"docId":"contract-purchase-0001","version":2,"type":"CONTRACT","title":"冷链水果采购合同（芒果，第 1 号）（修订版）",
               "facts":[{"key":"unit_price","value":"75790 元/吨"},{"key":"temperature_excursion","value":"15 分钟"}]}
            ]}
            """;

    private Fixtures() {
    }

    static JsonNode json(String text) {
        return Api.JSON.readTree(text);
    }

    static Story story() {
        return Story.from(json(MANIFEST));
    }
}
