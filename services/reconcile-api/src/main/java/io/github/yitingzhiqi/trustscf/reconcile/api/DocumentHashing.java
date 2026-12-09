package io.github.yitingzhiqi.trustscf.reconcile.api;

import io.github.yitingzhiqi.trustscf.ledger.api.BusinessKey;
import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.TreeMap;

/**
 * The canonical hashing rule of ADR-0013. A document's hash is the SHA-256 of its canonical JSON:
 * <ul>
 *   <li>an object with the fields {@code amount, batchNo, currency, docNo, docType, invoiceNo,
 *       issuedOn, orderNo, quantity, sourceParty}, keys in lexicographic (code point) order;
 *       absent fields are left out, never written as {@code null}</li>
 *   <li>no whitespace anywhere outside string values</li>
 *   <li>{@code amount} as a string with exactly two decimals ({@code "1234.50"}); {@code quantity} as
 *       a JSON integer; {@code issuedOn} as an ISO date string ({@code "2026-12-09"}); enums by name</li>
 *   <li>UTF-8 bytes. Identifiers are ASCII by construction, so no string needs escaping</li>
 * </ul>
 * Changing anything here makes every anchored hash unverifiable: treat it as a contract.
 */
public final class DocumentHashing {

    private DocumentHashing() {
    }

    public static String canonicalJson(ReconDocument d) {
        Map<String, String> fields = new TreeMap<>();
        fields.put("batchNo", string(d.batchNo()));
        fields.put("docNo", string(d.docNo()));
        fields.put("docType", string(d.docType().name()));
        fields.put("sourceParty", string(d.sourceParty().name()));
        if (d.orderNo() != null) {
            fields.put("orderNo", string(d.orderNo()));
        }
        if (d.invoiceNo() != null) {
            fields.put("invoiceNo", string(d.invoiceNo()));
        }
        if (d.quantity() != null) {
            fields.put("quantity", Integer.toString(d.quantity()));
        }
        if (d.amount() != null) {
            fields.put("amount", string(d.amount().setScale(2).toPlainString()));
        }
        if (d.currency() != null) {
            fields.put("currency", string(d.currency()));
        }
        if (d.issuedOn() != null) {
            fields.put("issuedOn", string(d.issuedOn().toString()));
        }
        var json = new StringBuilder("{");
        fields.forEach((key, value) -> {
            if (json.length() > 1) {
                json.append(',');
            }
            json.append('"').append(key).append("\":").append(value);
        });
        return json.append('}').toString();
    }

    public static Digest hash(ReconDocument d) {
        return Digest.sha256(canonicalJson(d).getBytes(StandardCharsets.UTF_8));
    }

    public static BusinessKey businessKey(ReconDocument d) {
        return BusinessKey.of(d.businessKey());
    }

    /** Every value written here is an identifier, enum name, number or date: JSON-safe without escaping. */
    private static String string(String value) {
        return '"' + value + '"';
    }
}
