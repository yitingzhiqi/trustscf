package io.github.yitingzhiqi.trustscf.common.core.logging;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Last line of defence against secrets and personal data in logs.
 *
 * <p>Code must still avoid logging such values in the first place (AGENTS.md section 7); this
 * class masks what slips through: values of sensitive keys ({@code password=...}), bearer tokens,
 * mainland China mobile numbers and resident ID numbers.
 */
public final class SensitiveDataMasker {

    /** Replacement for a fully hidden value. */
    public static final String MASK = "******";

    private static final Set<String> SENSITIVE_KEYS = Set.of(
            "password", "passwd", "pwd", "secret", "token", "accesstoken", "refreshtoken", "apikey",
            "authorization", "accesskey", "secretkey", "privatekey", "credential", "credentials",
            "idcard", "idno", "mobile", "phone");

    private static final Pattern KEY_VALUE = Pattern.compile(
            "(?i)\\b(password|passwd|pwd|secret|token|access_?token|refresh_?token|api_?key|access_?key|secret_?key|private_?key|credentials?|authorization|proxy-authorization)"
                    // Separator, allowing the key's closing quote: password=, password: and "password": (also JSON escaped as \").
                    + "(\\\\?[\"']?\\s*[=:]\\s*)"
                    // Value, escape-aware: \"escaped JSON\", "double", 'single' (an unterminated quote masks to the end), or bare.
                    + "(" + "(?:bearer|basic|digest)\\s+[^\\s,;&}\"']+"
                    + "|" + "\\\\\"(?:\\\\.|[^\\\\])*?(?:\\\\\"(?=[,}\\]\\s]|$)|$)"
                    + "|" + "\"(?:[^\"\\\\]|\\\\.)*(?:\"|$)"
                    + "|" + "'(?:[^'\\\\]|\\\\.)*(?:'|$)"
                    + "|" + "[^\\s,;&}\"']+" + ")");

    /** Any length: even a 4-character Basic credential is a full user:password pair. Over-masking "basic x" is acceptable. */
    private static final Pattern BEARER = Pattern.compile("(?i)\\b(bearer|basic)\\s+[A-Za-z0-9._~+/=-]+");

    private static final Pattern MOBILE = Pattern.compile("(?<![0-9A-Za-z])(1[3-9][0-9])[0-9]{4}([0-9]{4})(?![0-9A-Za-z])");

    private static final Pattern ID_CARD = Pattern.compile("(?<![0-9A-Za-z])([0-9]{3})[0-9]{11}([0-9]{3}[0-9Xx])(?![0-9A-Za-z])");

    private SensitiveDataMasker() {
    }

    /**
     * Whether a field or MDC key name holds sensitive data. Case, {@code _}, {@code -} and
     * {@code .} are ignored, and dotted paths are judged by their last segment.
     */
    public static boolean isSensitiveKey(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        var last = name.substring(name.lastIndexOf('.') + 1);
        var normalized = last.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
        return SENSITIVE_KEYS.contains(normalized);
    }

    /** Masks sensitive fragments inside free text, such as a log message. */
    public static String maskText(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        var masked = KEY_VALUE.matcher(text).replaceAll(m -> Matcher.quoteReplacement(m.group(1) + m.group(2) + MASK));
        masked = BEARER.matcher(masked).replaceAll(m -> Matcher.quoteReplacement(m.group(1) + " " + MASK));
        masked = ID_CARD.matcher(masked).replaceAll("$1***********$2");
        return MOBILE.matcher(masked).replaceAll("$1****$2");
    }
}
