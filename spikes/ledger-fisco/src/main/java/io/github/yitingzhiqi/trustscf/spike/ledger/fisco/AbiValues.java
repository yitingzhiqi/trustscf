package io.github.yitingzhiqi.trustscf.spike.ledger.fisco;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.fisco.bcos.sdk.v3.codec.datatypes.Type;

/**
 * Normalises values decoded by the FISCO SDK to plain Java values. Depending on the SDK path, a
 * value may arrive as an ABI type ({@code Uint8}, {@code Bytes32}, {@code DynamicArray}), as a
 * plain Java value, or (for bytes) as a hex string; all three are accepted.
 */
final class AbiValues {

    private AbiValues() {
    }

    static List<Object> unwrapAll(List<?> types) {
        List<Object> out = new ArrayList<>(types.size());
        for (Object t : types) {
            out.add(unwrap(t));
        }
        return out;
    }

    static Object unwrap(Object value) {
        Object v = value instanceof Type<?> t ? t.getValue() : value;
        if (v instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(unwrap(item));
            }
            return out;
        }
        return v;
    }

    static BigInteger toBigInteger(Object value) {
        Object v = unwrap(value);
        if (v instanceof BigInteger b) {
            return b;
        }
        if (v instanceof Number n) {
            return BigInteger.valueOf(n.longValue());
        }
        if (v instanceof String str) {
            return str.startsWith("0x") ? new BigInteger(str.substring(2), 16) : new BigInteger(str);
        }
        throw new IllegalArgumentException("Expected an integer ABI value, got " + describe(v));
    }

    static byte[] toBytes(Object value) {
        Object v = unwrap(value);
        if (v instanceof byte[] b) {
            return b;
        }
        if (v instanceof String hex) {
            return HexFormat.of().parseHex(hex.startsWith("0x") ? hex.substring(2) : hex);
        }
        throw new IllegalArgumentException("Expected a bytes ABI value, got " + describe(v));
    }

    static boolean toBoolean(Object value) {
        Object v = unwrap(value);
        if (v instanceof Boolean b) {
            return b;
        }
        throw new IllegalArgumentException("Expected a bool ABI value, got " + describe(v));
    }

    static List<?> toList(Object value) {
        Object v = unwrap(value);
        if (v instanceof List<?> l) {
            return l;
        }
        throw new IllegalArgumentException("Expected an array ABI value, got " + describe(v));
    }

    private static String describe(Object v) {
        return v == null ? "null" : v.getClass().getName();
    }
}
