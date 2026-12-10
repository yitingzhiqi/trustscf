package io.github.yitingzhiqi.trustscf.docdatagen;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Generates Chinese Markdown contracts and policies for the cold-chain fruit story. Everything is invented:
 * company names are built from fixed word lists, people appear only as roles, and the same seed always gives
 * the same documents. Every number a reader might be asked about is recorded as a {@link Fact}.
 */
public final class DocumentGenerator {

    /** The kinds of document, in the order they are generated. */
    enum Kind {
        PURCHASE("contract-purchase", "CONTRACT", "冷链水果采购合同"),
        FACTORING("contract-factoring", "CONTRACT", "应收账款保理合同"),
        WAREHOUSING("contract-warehousing", "CONTRACT", "冷链仓储服务合同"),
        FINANCING_POLICY("policy-financing", "POLICY", "供应链融资审批管理办法"),
        COLD_CHAIN_POLICY("policy-cold-chain", "POLICY", "冷链温控与异常处置规定"),
        CONFIRMATION_POLICY("policy-confirmation", "POLICY", "应收账款确权操作规程");

        final String idPrefix;
        final String type;
        final String title;

        Kind(String idPrefix, String type, String title) {
            this.idPrefix = idPrefix;
            this.type = type;
            this.title = title;
        }

        boolean isContract() {
            return type.equals("CONTRACT");
        }
    }

    private static final String[] CITY = {"青禾", "远航", "恒鲜", "北辰", "南岭", "海川", "云杉", "白鹭", "金穗", "长风"};
    private static final String[] FRUIT = {"车厘子", "蓝莓", "芒果", "榴莲", "猕猴桃", "荔枝", "山竹", "牛油果"};
    private static final String[] ORIGIN = {"智利", "秘鲁", "泰国", "越南", "新西兰", "海南", "云南", "广西"};

    private final Random random;
    private final LocalDate baseDate;

    public DocumentGenerator(long seed, LocalDate baseDate) {
        this.random = new Random(seed);
        this.baseDate = baseDate;
    }

    /** {@code contracts} of each contract kind and {@code policies} of each policy kind. */
    public List<GeneratedDocument> generate(int contracts, int policies) {
        var result = new ArrayList<GeneratedDocument>();
        for (Kind kind : Kind.values()) {
            int count = kind.isContract() ? contracts : policies;
            for (int i = 1; i <= count; i++) {
                String docId = "%s-%04d".formatted(kind.idPrefix, i);
                result.add(switch (kind) {
                    case PURCHASE -> purchase(docId, i);
                    case FACTORING -> factoring(docId, i);
                    case WAREHOUSING -> warehousing(docId, i);
                    case FINANCING_POLICY -> financingPolicy(docId, i);
                    case COLD_CHAIN_POLICY -> coldChainPolicy(docId, i);
                    case CONFIRMATION_POLICY -> confirmationPolicy(docId, i);
                });
            }
        }
        return result;
    }

    /**
     * A second version of {@code original}: one fact changes (the first one whose key is in the revisable set)
     * and a revision note is appended. Models a contract amendment, which knowledge stores as version 2.
     */
    public GeneratedDocument revise(GeneratedDocument original) {
        for (int i = 0; i < original.facts().size(); i++) {
            Fact fact = original.facts().get(i);
            String changed = changedValue(fact);
            if (changed == null) {
                continue;
            }
            String markdown = original.markdown().replace(fact.label() + "：" + fact.value(),
                    fact.label() + "：" + changed);
            markdown += "\n## 修订说明\n\n本版本将" + fact.label() + "由 " + fact.value() + " 调整为 " + changed
                    + "，其余条款不变。\n";
            var facts = new ArrayList<>(original.facts());
            facts.set(i, new Fact(fact.key(), fact.label(), changed, fact.section()));
            return new GeneratedDocument(original.docId(), original.type(), original.version() + 1,
                    original.title() + "（修订版）", markdown, List.copyOf(facts));
        }
        throw new IllegalArgumentException(original.docId() + " has no revisable fact");
    }

    private static final Pattern LEADING_NUMBER = Pattern.compile("(\\d+(?:\\.\\d+)?)(.*)", Pattern.DOTALL);
    /** Prices and rates a revision raises by 10 %. */
    private static final Set<String> RAISED = Set.of("unit_price", "financing_rate", "storage_fee");
    /** Limits and periods a revision doubles. */
    private static final Set<String> DOUBLED = Set.of("max_single_amount", "max_alarm_minutes", "confirm_days");

    /** The revised value of a revisable fact, or null for facts that a revision leaves alone. */
    private static String changedValue(Fact fact) {
        boolean raise = RAISED.contains(fact.key());
        if (!raise && !DOUBLED.contains(fact.key())) {
            return null;
        }
        var m = LEADING_NUMBER.matcher(fact.value());
        if (!m.matches()) {
            return null;
        }
        BigDecimal v = new BigDecimal(m.group(1));
        BigDecimal changed = raise
                ? v.add(v.movePointLeft(1)).setScale(v.scale(), RoundingMode.HALF_UP)
                : v.multiply(BigDecimal.valueOf(2));
        return changed.toPlainString() + m.group(2);
    }

    // ---- contracts ------------------------------------------------------------------------------

    private GeneratedDocument purchase(String docId, int n) {
        String buyer = company("果业");
        String seller = company("农产品");
        String fruit = pick(FRUIT);
        String origin = pick(ORIGIN);
        int tons = 10 + random.nextInt(91);
        BigDecimal price = money(18_000, 90_000, 100);
        BigDecimal total = price.multiply(BigDecimal.valueOf(tons));
        int minTemp = random.nextInt(3);
        int maxTemp = minTemp + 2 + random.nextInt(4);
        int deliveryDays = 5 + random.nextInt(26);
        int paymentDays = 30 + 15 * random.nextInt(7);
        String penalty = percent(1, 10, 1);
        LocalDate signed = baseDate.plusDays(random.nextInt(60));

        var d = new Doc(docId, Kind.PURCHASE, "%s（%s，第 %d 号）".formatted(Kind.PURCHASE.title, fruit, n));
        d.line("合同编号：PC-%s-%04d".formatted(signed.getYear(), n));
        d.fact("signed_on", "签订日期", signed.toString());
        d.section("第一条 合同双方");
        d.fact("buyer", "买方", buyer);
        d.fact("seller", "卖方", seller);
        d.line("双方各由授权代表签署本合同。");
        d.section("第二条 标的与数量");
        d.fact("goods", "货物", origin + "产" + fruit);
        d.fact("quantity", "数量", tons + " 吨");
        d.fact("unit_price", "单价", price.toPlainString() + " 元/吨");
        d.fact("total_amount", "合同总价", total.toPlainString() + " 元");
        d.section("第三条 交付与冷链要求");
        d.fact("delivery_days", "交货期限", "合同签订后 " + deliveryDays + " 日内");
        d.fact("temperature_range", "运输温度区间", minTemp + "℃ 至 " + maxTemp + "℃");
        d.line("运输全程须接入设备温度监测，温度数据批次哈希上链存证，作为质量争议的依据。");
        d.fact("temperature_excursion", "单次超温容忍时长", (10 + 5 * random.nextInt(5)) + " 分钟");
        d.section("第四条 验收与付款");
        d.line("买方应在到货后 2 个工作日内完成验收并出具收货单。");
        d.fact("payment_days", "付款账期", "验收合格后 " + paymentDays + " 日");
        d.line("卖方可将本合同项下应收账款转让给保理机构，买方应配合确权。");
        d.section("第五条 违约责任");
        d.fact("late_penalty", "逾期交货违约金", "每日按合同总价的 " + penalty + " 计");
        d.line("因冷链温度超出约定区间导致货物损坏的，由责任方承担全部损失。");
        d.section("第六条 争议解决");
        d.line("双方协商不成的，提交买方所在地人民法院诉讼解决。");
        return d.build();
    }

    private GeneratedDocument factoring(String docId, int n) {
        String factor = company("商业保理");
        String seller = company("农产品");
        String buyer = company("果业");
        BigDecimal amount = money(500_000, 5_000_000, 1000);
        String advance = percent(60, 90, 0);
        String rate = percent(4, 12, 2);
        int term = 60 + 30 * random.nextInt(6);
        LocalDate signed = baseDate.plusDays(random.nextInt(60));

        var d = new Doc(docId, Kind.FACTORING, "%s（第 %d 号）".formatted(Kind.FACTORING.title, n));
        d.line("合同编号：FC-%s-%04d".formatted(signed.getYear(), n));
        d.fact("signed_on", "签订日期", signed.toString());
        d.section("第一条 合同各方");
        d.fact("factor", "保理商", factor);
        d.fact("seller", "卖方（债权人）", seller);
        d.fact("debtor", "买方（债务人）", buyer);
        d.section("第二条 转让的应收账款");
        d.fact("receivable_amount", "应收账款金额", amount.toPlainString() + " 元");
        d.line("应收账款须经买方在平台上确权，确权记录与状态变更上链存证后方可融资。");
        d.section("第三条 融资与费用");
        d.fact("advance_ratio", "融资比例", "应收账款金额的 " + advance);
        d.fact("financing_rate", "年化融资利率", rate);
        d.fact("financing_term", "融资期限", term + " 天");
        d.line("利息按实际占用天数计算，一年按 360 天计。");
        d.section("第四条 回款与结清");
        d.line("买方到期付款至保理专户，保理商扣除融资本息后将余款退还卖方，融资结清。");
        d.fact("recourse", "追索权", random.nextBoolean() ? "有追索权" : "无追索权");
        d.section("第五条 风险控制");
        d.line("对账出现差异或冷链存证校验不一致时，保理商有权暂停放款并要求补充材料。");
        return d.build();
    }

    private GeneratedDocument warehousing(String docId, int n) {
        String depositor = company("果业");
        String warehouse = company("冷链物流");
        int pallets = 50 + random.nextInt(451);
        BigDecimal fee = money(30, 120, 1).setScale(2, RoundingMode.UNNECESSARY);
        int minTemp = -2 + random.nextInt(3);
        int maxTemp = minTemp + 3 + random.nextInt(3);
        LocalDate start = baseDate.plusDays(random.nextInt(30));

        var d = new Doc(docId, Kind.WAREHOUSING, "%s（第 %d 号）".formatted(Kind.WAREHOUSING.title, n));
        d.line("合同编号：WC-%s-%04d".formatted(start.getYear(), n));
        d.section("第一条 合同双方");
        d.fact("depositor", "存货人", depositor);
        d.fact("warehouse", "仓储方", warehouse);
        d.section("第二条 仓储内容");
        d.fact("pallets", "仓储规模", pallets + " 个托盘位");
        d.fact("storage_temperature", "库内温度", minTemp + "℃ 至 " + maxTemp + "℃");
        d.fact("start_on", "起租日期", start.toString());
        d.fact("storage_term", "租期", (3 + random.nextInt(10)) + " 个月");
        d.section("第三条 费用");
        d.fact("storage_fee", "仓储费", fee.toPlainString() + " 元/托盘/天");
        d.line("仓储费按月结算，次月 10 日前支付。");
        d.section("第四条 温控与赔偿");
        d.line("仓储方应每 5 分钟记录一次库内温度并保存不少于两年。");
        d.fact("compensation", "货损赔偿上限", "单次事故不超过货值的 " + percent(50, 100, 0));
        return d.build();
    }

    // ---- policies -------------------------------------------------------------------------------

    private GeneratedDocument financingPolicy(String docId, int n) {
        long maxSingle = 1_000_000L * (2 + random.nextInt(9));
        int committee = 3 + random.nextInt(3);
        var d = new Doc(docId, Kind.FINANCING_POLICY, "%s（%d 版）".formatted(Kind.FINANCING_POLICY.title, 2026 + n - 1));
        d.section("第一章 总则");
        d.line("本办法适用于平台上基于应收账款的供应链融资业务。所有放款须经人工审批，系统与智能助手不得自动放款。");
        d.section("第二章 准入条件");
        d.fact("min_confirmed", "融资前提", "应收账款已由买方确权且状态已上链");
        d.fact("max_single_amount", "单笔融资上限", maxSingle + " 元");
        d.fact("max_advance_ratio", "最高融资比例", percent(70, 90, 0));
        d.section("第三章 审批流程");
        d.fact("committee_size", "超过单笔上限时的审批人数", committee + " 人");
        d.fact("approval_sla", "审批时限", (1 + random.nextInt(3)) + " 个工作日");
        d.line("审批人应查看对账结果与冷链存证校验结果；任何一项不一致，不得批准。");
        d.section("第四章 贷后管理");
        d.fact("overdue_warning", "逾期预警", "到期前 " + (3 + random.nextInt(8)) + " 日提醒买方付款");
        return d.build();
    }

    private GeneratedDocument coldChainPolicy(String docId, int n) {
        int alarm = 5 * (1 + random.nextInt(4));
        var d = new Doc(docId, Kind.COLD_CHAIN_POLICY, "%s（%d 版）".formatted(Kind.COLD_CHAIN_POLICY.title, 2026 + n - 1));
        d.section("第一章 适用范围");
        d.line("本规定适用于平台承运与仓储的全部生鲜冷链货物。");
        d.section("第二章 温度监测");
        d.fact("sampling_interval", "温度采样间隔", (1 + random.nextInt(5)) + " 分钟");
        d.fact("max_alarm_minutes", "连续超温告警阈值", alarm + " 分钟");
        d.line("设备上报的数据须带设备签名，按批次计算 Merkle 根并上链存证。");
        d.section("第三章 异常处置");
        d.fact("response_minutes", "告警响应时限", (10 + 5 * random.nextInt(4)) + " 分钟");
        d.line("连续超温达到告警阈值的批次，须暂停相关应收账款的融资审批，待质量复核后再恢复。");
        d.fact("retention_years", "温度记录保存期限", (2 + random.nextInt(4)) + " 年");
        return d.build();
    }

    private GeneratedDocument confirmationPolicy(String docId, int n) {
        var d = new Doc(docId, Kind.CONFIRMATION_POLICY, "%s（%d 版）".formatted(Kind.CONFIRMATION_POLICY.title, 2026 + n - 1));
        d.section("第一章 目的");
        d.line("规范买方对应收账款的确认，防止虚假贸易背景融资。");
        d.section("第二章 确权条件");
        d.line("确权前须完成订单、收货单、发票三方核对，金额与数量一致。");
        d.fact("confirm_days", "确权时限", (3 + random.nextInt(8)) + " 个工作日");
        d.fact("amount_tolerance", "金额差异容忍度", "不超过 " + percent(0, 1, 1));
        d.section("第三章 确权记录");
        d.line("确权结果以状态变更形式上链，任何一方均可凭业务编号查询链上历史。");
        d.fact("reconfirm", "撤销确权", "确权后不得撤销，如有错误须走争议处理流程");
        return d.build();
    }

    // ---- helpers --------------------------------------------------------------------------------

    private String company(String industry) {
        return pick(CITY) + pick(new String[] {"", "新", "宏", "瑞"}) + industry + "有限公司";
    }

    private String pick(String[] values) {
        return values[random.nextInt(values.length)];
    }

    /** A whole-yuan amount in [min, max), rounded down to a multiple of {@code step}. */
    private BigDecimal money(long min, long max, long step) {
        long v = min + (long) (random.nextDouble() * (max - min));
        return BigDecimal.valueOf(v / step * step);
    }

    private String percent(int min, int max, int scale) {
        BigDecimal v = BigDecimal.valueOf(min + random.nextDouble() * (max - min)).setScale(scale, RoundingMode.HALF_UP);
        return v.toPlainString() + "%";
    }

    /** Builds the Markdown and the fact list together, so a fact is always stated exactly as recorded. */
    private static final class Doc {
        private final String docId;
        private final Kind kind;
        private final String title;
        private final StringBuilder md = new StringBuilder();
        private final List<Fact> facts = new ArrayList<>();
        private String section = "";

        Doc(String docId, Kind kind, String title) {
            this.docId = docId;
            this.kind = kind;
            this.title = title;
            md.append("# ").append(title).append("\n\n");
            md.append("> 合成数据，仅用于 TrustSCF 演示，与任何真实主体无关。\n\n");
        }

        void section(String heading) {
            section = heading;
            md.append("\n## ").append(heading).append("\n\n");
        }

        void line(String text) {
            if (md.charAt(md.length() - 2) != '\n') {
                // A paragraph right after a fact list needs a blank line, or Markdown folds it into the last item.
                md.append('\n');
            }
            md.append(text).append("\n\n");
        }

        void fact(String key, String label, String value) {
            facts.add(new Fact(key, label, value, section.isEmpty() ? title : section));
            md.append("- ").append(label).append("：").append(value).append("\n");
        }

        GeneratedDocument build() {
            return new GeneratedDocument(docId, kind.type, 1, title, md.toString(), List.copyOf(facts));
        }
    }
}
