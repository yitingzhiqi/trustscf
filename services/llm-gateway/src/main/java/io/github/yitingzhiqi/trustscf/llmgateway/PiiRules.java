package io.github.yitingzhiqi.trustscf.llmgateway;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/** Declaration order is the priority when matches overlap. */
enum PiiRules {
    ID_CARD(PiiRules::validIdCard,
            digits("[0-9]{17}[0-9Xx]"),
            digits("[0-9]{6}([ -])[0-9]{8}\\1[0-9]{3}[0-9Xx]")),
    CREDIT_CODE(PiiRules::validCreditCode,
            digits("(?i:[1-9ANY][0-9A-HJ-NP-RTUWXY][0-9]{6}[0-9A-HJ-NP-RTUWXY]{10})")),
    BANK_CARD(PiiRules::validBankCard,
            digits("[0-9]{16,19}"),
            digits("[3-6][0-9]{3}([ -])[0-9]{4}\\1[0-9]{4}\\1[0-9]{4}\\1[0-9]{1,3}"),
            digits("[3-6][0-9]{3}([ -])[0-9]{4}\\1[0-9]{4}\\1[0-9]{4}")),
    PHONE(value -> true,
            digits("(?:(?:\\+86|0086|86)[ -]?)?1[3-9][0-9]{9}"),
            digits("(?:(?:\\+86|0086|86)[ -]?)?1[3-9][0-9]([ -])[0-9]{4}\\1[0-9]{4}")),
    EMAIL(value -> true, bounded("[A-Za-z0-9_%+-]", "[A-Za-z0-9_%+-](?:[A-Za-z0-9_%+.-]{0,62}[A-Za-z0-9_%+-])?"
            + "@(?:[A-Za-z0-9][A-Za-z0-9-]{0,62}+(?<!-)\\.){1,126}[A-Za-z]{2,63}"));

    private static final int[] ID_WEIGHTS = {7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2};
    private static final String ID_CHECK_DIGITS = "10X98765432";
    private static final String CREDIT_CODE_CHARACTERS = "0123456789ABCDEFGHJKLMNPQRTUWXY";

    private final Predicate<String> validator;
    private final List<Pattern> patterns;

    PiiRules(Predicate<String> validator, Pattern... patterns) {
        this.validator = validator;
        this.patterns = List.of(patterns);
    }

    List<Pattern> patterns() {
        return patterns;
    }

    boolean valid(String value) {
        return validator.test(value);
    }

    /** The same for every spelling of one identifier: separators, letter case and a country prefix do not count. */
    String canonical(String value) {
        return switch (this) {
            case ID_CARD, CREDIT_CODE -> compact(value).toUpperCase(Locale.ROOT);
            case BANK_CARD -> compact(value);
            case PHONE -> {
                String digits = compact(value);
                yield digits.substring(digits.length() - 11);
            }
            case EMAIL -> value.toLowerCase(Locale.ROOT);
        };
    }

    /**
     * Prompts often carry serialized JSON, where a line break is the two characters {@code \n}. A match may
     * follow such an escape but must not start inside it, or the replacement would leave an invalid escape. The first character is
     * tested before the lookbehinds because most positions in a prompt fail there.
     */
    private static Pattern bounded(String first, String expression) {
        return Pattern.compile("(?=" + first + ")(?:(?<![0-9A-Za-z])|(?<=\\\\[nrtbf])|(?<=\\\\u[0-9A-Fa-f]{4}))"
                + "(?<!\\\\(?=[nrtbf]|u[0-9A-Fa-f]{4}))(?:" + expression + ")(?![0-9A-Za-z])");
    }

    /** Also skips the fraction of a value such as 0.8234567890123456, a common shape for scores. */
    private static Pattern digits(String expression) {
        return bounded("[0-9+ANYany]", "(?<!(?<![0-9])0\\.)(?:" + expression + ")");
    }

    private static String compact(String value) {
        return value.replace(" ", "").replace("-", "");
    }

    /** GB 32100-2015: base-31 characters weighted by powers of three. */
    private static boolean validCreditCode(String value) {
        String code = value.toUpperCase(Locale.ROOT);
        int sum = 0;
        int weight = 1;
        for (int i = 0; i < 17; i++) {
            sum += CREDIT_CODE_CHARACTERS.indexOf(code.charAt(i)) * weight;
            weight = weight * 3 % 31;
        }
        return CREDIT_CODE_CHARACTERS.indexOf(code.charAt(17)) == (31 - sum % 31) % 31;
    }

    private static boolean validIdCard(String text) {
        String value = compact(text);
        try {
            if (LocalDate.parse(value.substring(6, 14), DateTimeFormatter.BASIC_ISO_DATE).getYear() == 0) {
                return false;
            }
        } catch (DateTimeParseException ignored) {
            return false;
        }
        int sum = 0;
        for (int i = 0; i < ID_WEIGHTS.length; i++) {
            sum += (value.charAt(i) - '0') * ID_WEIGHTS[i];
        }
        return ID_CHECK_DIGITS.charAt(sum % 11) == Character.toUpperCase(value.charAt(17));
    }

    private static boolean validBankCard(String text) {
        String value = compact(text);
        int sum = 0;
        boolean doubleDigit = false;
        for (int i = value.length() - 1; i >= 0; i--) {
            int digit = value.charAt(i) - '0';
            if (doubleDigit) {
                digit *= 2;
                if (digit > 9) {
                    digit -= 9;
                }
            }
            sum += digit;
            doubleDigit = !doubleDigit;
        }
        return sum % 10 == 0;
    }
}
