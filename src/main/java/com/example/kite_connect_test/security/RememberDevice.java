package com.example.kite_connect_test.security;

import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.web.authentication.rememberme.TokenBasedRememberMeServices;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.HexFormat;

/**
 * "Remember this device" on the login page. Ticking it gives that browser a signed cookie that logs it back in
 * for {@link #VALID_FOR}, even though EC2 starts a new instance each day.
 *
 * <p>The cookie is signed with a key derived from the Kite API secret, so every daily instance accepts it with no
 * new setting, and with a fingerprint of the page password, so changing either one logs out every remembered
 * device. (Spring's default signs with the stored password hash, which is salted afresh on each start and would
 * end the login every day.) The cookie is HttpOnly, SameSite=Lax, and https-only when https is on. Logging out
 * deletes it from that browser.
 */
public final class RememberDevice extends TokenBasedRememberMeServices {

    public static final Duration VALID_FOR = Duration.ofDays(30);

    private final String passwordFingerprint;

    private RememberDevice(String key, UserDetailsService users, String password, boolean secureCookie) {
        super(key, users, RememberMeTokenAlgorithm.SHA256);
        setMatchingAlgorithm(RememberMeTokenAlgorithm.SHA256);
        setTokenValiditySeconds((int) VALID_FOR.toSeconds());
        setUseSecureCookie(secureCookie);
        setCookieCustomizer(c -> c.setAttribute("SameSite", "Lax"));
        this.passwordFingerprint = hmac(key, "password:" + password);
    }

    /** Null (no "remember" option) when there is no page password or no Kite API secret to sign with. */
    public static RememberDevice create(String apiSecret, String password, UserDetailsService users, boolean secureCookie) {
        if (apiSecret == null || apiSecret.isBlank() || password == null || password.isBlank()) return null;
        return new RememberDevice(keyFrom(apiSecret), users, password, secureCookie);
    }

    static String keyFrom(String apiSecret) {
        return hmac(apiSecret, "kite-ui-remember-device-v1");
    }

    @Override
    protected String makeTokenSignature(long tokenExpiryTime, String username, String password,
                                        RememberMeTokenAlgorithm algorithm) {
        return super.makeTokenSignature(tokenExpiryTime, username, passwordFingerprint, algorithm);
    }

    @Override
    @SuppressWarnings("deprecation")
    protected String makeTokenSignature(long tokenExpiryTime, String username, String password) {
        return makeTokenSignature(tokenExpiryTime, username, password, RememberMeTokenAlgorithm.SHA256);
    }

    private static String hmac(String key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
