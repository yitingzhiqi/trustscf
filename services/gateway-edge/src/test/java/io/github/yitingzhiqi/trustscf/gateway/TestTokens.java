package io.github.yitingzhiqi.trustscf.gateway;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.function.UnaryOperator;

/** Mints HS256 test tokens. The keys are random per JVM and exist only in tests. */
final class TestTokens {

    static final byte[] KEY = randomKey();
    static final String SECRET = Base64.getEncoder().encodeToString(KEY);
    static final String ISSUER = "trustscf-test";
    static final String AUDIENCE = "trustscf-api";

    private TestTokens() {
    }

    private static byte[] randomKey() {
        var key = new byte[32];
        new java.security.SecureRandom().nextBytes(key);
        return key;
    }

    static String valid(String subject) {
        return sign(KEY, b -> b.subject(subject));
    }

    /** A valid token for {@code subject} after {@code customizer} tweaked its claims. */
    static String sign(byte[] key, UnaryOperator<JWTClaimsSet.Builder> customizer) {
        var now = Instant.now();
        var claims = new JWTClaimsSet.Builder()
                .issuer(ISSUER)
                .audience(AUDIENCE)
                .subject("partner-a")
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(300)));
        try {
            var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), customizer.apply(claims).build());
            jwt.sign(new MACSigner(key));
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    /** An unsigned token ({@code alg: none}) with otherwise valid claims. */
    static String unsigned(String subject) {
        var enc = Base64.getUrlEncoder().withoutPadding();
        var header = enc.encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8));
        var exp = Instant.now().plusSeconds(300).getEpochSecond();
        var payload = enc.encodeToString(("{\"iss\":\"" + ISSUER + "\",\"aud\":\"" + AUDIENCE + "\",\"sub\":\""
                + subject + "\",\"exp\":" + exp + "}").getBytes(StandardCharsets.UTF_8));
        return header + "." + payload + ".";
    }
}
