package io.github.yitingzhiqi.trustscf.mcp;

import io.github.yitingzhiqi.trustscf.scf.events.BatchNumbers;
import java.util.regex.Pattern;

/** Checks tool arguments before they become part of a URL; a bad one is answered without any request. */
final class Arguments {

    private static final Pattern NUMERIC_ID = Pattern.compile("[1-9][0-9]{0,18}");
    /** The rules of the services: knowledge DocumentIds, ledger BusinessKey. */
    private static final Pattern DOC_ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,47}");
    private static final Pattern BUSINESS_KEY = Pattern.compile("[A-Za-z0-9][A-Za-z0-9:._-]{0,127}");

    private Arguments() {
    }

    static String numericId(String name, String value) {
        return matching(NUMERIC_ID, name, value, "十进制数字字符串");
    }

    static String docId(String value) {
        return matching(DOC_ID, "docId", value, "小写字母、数字和连字符，最长 48 位");
    }

    static String businessKey(String value) {
        return matching(BUSINESS_KEY, "businessKey", value, "字母、数字和 : . _ -，最长 128 位");
    }

    static String batchNo(String value) {
        String trimmed = value == null ? "" : value.trim();
        if (!BatchNumbers.isValid(trimmed)) {
            throw new ToolFailure("batchNo 应为字母、数字、_ 和 -，最长 40 位");
        }
        return trimmed;
    }

    private static String matching(Pattern pattern, String name, String value, String rule) {
        String trimmed = value == null ? "" : value.trim();
        if (!pattern.matcher(trimmed).matches()) {
            throw new ToolFailure(name + " 应为" + rule);
        }
        return trimmed;
    }
}
