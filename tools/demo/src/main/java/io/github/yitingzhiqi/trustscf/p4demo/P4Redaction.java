package io.github.yitingzhiqi.trustscf.p4demo;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import tools.jackson.core.JacksonException;

final class P4Redaction {

    private P4Redaction() {
    }

    static List<String> syntheticValues() {
        var random = ThreadLocalRandom.current();
        // Fictional area code and reserved .invalid domain; compute both check digits at runtime.
        String id = "990000" + "20010203" + random.nextInt(100, 999);
        int[] weights = {7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2};
        int weighted = 0;
        for (int i = 0; i < weights.length; i++) {
            weighted += (id.charAt(i) - '0') * weights[i];
        }
        String card = "999999" + random.nextInt(100000000, 999999999);
        int luhn = 0;
        for (int i = card.length() - 1; i >= 0; i--) {
            int digit = card.charAt(i) - '0';
            int term = (card.length() - i) % 2 == 1 ? digit * 2 : digit;
            luhn += term > 9 ? term - 9 : term;
        }
        return List.of("1990000" + random.nextInt(1000, 9999),
                id + "10X98765432".charAt(weighted % 11),
                card + ((10 - luhn % 10) % 10),
                "p4-demo-" + random.nextInt(1000, 9999) + "@example.invalid");
    }

    static boolean hasFourTypes(String line) {
        try {
            var entry = P4Demo.JSON.readTree(line);
            if (!"INFO".equals(entry.path("level").asString()) || !"demo-pii".equals(entry.path("callerId").asString())
                    || !"LLM gateway request".equals(entry.path("message").asString())) {
                return false;
            }
            var redactions = entry.path("redactions");
            return List.of("PHONE", "ID_CARD", "BANK_CARD", "EMAIL").stream()
                    .allMatch(type -> redactions.path(type).asInt() == 1);
        } catch (JacksonException e) {
            return false;
        }
    }
}
