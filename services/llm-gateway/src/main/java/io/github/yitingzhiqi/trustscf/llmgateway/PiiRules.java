package io.github.yitingzhiqi.trustscf.llmgateway;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.function.Predicate;
import java.util.regex.Pattern;

enum PiiRules {
    ID_CARD("[0-9]{17}[0-9Xx]", PiiRules::validIdCard),
    BANK_CARD("[0-9]{16,19}", PiiRules::validBankCard),
    PHONE("(?:(?:\\+86|86)[ -]?)?1[3-9][0-9]{9}", value -> true),
    EMAIL("[A-Za-z0-9_%+-](?:[A-Za-z0-9_%+.-]{0,62}[A-Za-z0-9_%+-])?"
            + "@(?:[A-Za-z0-9][A-Za-z0-9-]{0,62}+(?<!-)\\.){1,126}[A-Za-z]{2,63}", value -> true);

    private static final int[] ID_WEIGHTS = {7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2};
    private static final String ID_CHECK_DIGITS = "10X98765432";

    private final Pattern pattern;
    private final Predicate<String> validator;

    PiiRules(String expression, Predicate<String> validator) {
        this.pattern = Pattern.compile("(?<![0-9A-Za-z])(?:" + expression + ")(?![0-9A-Za-z])");
        this.validator = validator;
    }

    Pattern pattern() {
        return pattern;
    }

    boolean valid(String value) {
        return validator.test(value);
    }

    private static boolean validIdCard(String value) {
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

    private static boolean validBankCard(String value) {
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
