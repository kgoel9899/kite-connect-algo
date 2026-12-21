package com.example.kite_connect_test.security;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;

import static org.junit.jupiter.api.Assertions.*;

class RememberDeviceTest {

    private static final String SECRET = "kite-secret";
    private static final String PASSWORD = "correct horse battery";

    /** A fresh instance, as EC2 starts each day: the stored password hash gets a new salt every time. */
    private static RememberDevice instance(String secret, String password, boolean https) {
        UserDetailsService users = new InMemoryUserDetailsManager(User.withUsername("kg")
                .password(new BCryptPasswordEncoder().encode(password)).roles("OWNER").build());
        return RememberDevice.create(secret, password, users, https);
    }

    private static Cookie rememberedCookie(RememberDevice day1) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/login");
        request.setParameter("remember-me", "on");
        MockHttpServletResponse response = new MockHttpServletResponse();
        Authentication auth = UsernamePasswordAuthenticationToken.authenticated("kg", null, java.util.List.of());
        day1.loginSuccess(request, response, auth);
        Cookie cookie = response.getCookie("remember-me");
        assertNotNull(cookie, "ticking Remember me sets the cookie");
        return cookie;
    }

    private static Authentication openNextDay(RememberDevice day2, Cookie cookie) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/index.html");
        request.setCookies(cookie);
        return day2.autoLogin(request, new MockHttpServletResponse());
    }

    @Test
    void loginRememberedOnOneDayIsAcceptedByTheNextDaysInstance() {
        Cookie cookie = rememberedCookie(instance(SECRET, PASSWORD, true));
        Authentication auth = openNextDay(instance(SECRET, PASSWORD, true), cookie);
        assertNotNull(auth);
        assertEquals("kg", auth.getName());
    }

    @Test
    void cookieIsHttpsOnlyHiddenFromScriptsAndLastsThirtyDays() {
        Cookie cookie = rememberedCookie(instance(SECRET, PASSWORD, true));
        assertTrue(cookie.getSecure());
        assertTrue(cookie.isHttpOnly());
        assertEquals("Lax", cookie.getAttribute("SameSite"));
        assertEquals(30 * 24 * 3600, cookie.getMaxAge());
    }

    @Test
    void withoutTheBoxTickedNothingIsRemembered() {
        MockHttpServletResponse response = new MockHttpServletResponse();
        instance(SECRET, PASSWORD, true).loginSuccess(new MockHttpServletRequest("POST", "/login"), response,
                UsernamePasswordAuthenticationToken.authenticated("kg", null, java.util.List.of()));
        assertNull(response.getCookie("remember-me"));
    }

    @Test
    void changingThePasswordOrTheKiteSecretLogsOutRememberedDevices() {
        Cookie cookie = rememberedCookie(instance(SECRET, PASSWORD, true));
        assertNull(openNextDay(instance(SECRET, "a new password", true), cookie));
        assertNull(openNextDay(instance("new-kite-secret", PASSWORD, true), cookie));
    }

    @Test
    void aTamperedCookieIsRefused() {
        Cookie cookie = rememberedCookie(instance(SECRET, PASSWORD, true));
        String value = new String(java.util.Base64.getDecoder().decode(cookie.getValue()));
        String[] parts = value.split(":");
        parts[1] = String.valueOf(Long.parseLong(parts[1]) + 1_000_000_000L);
        Cookie forged = new Cookie("remember-me",
                java.util.Base64.getEncoder().encodeToString(String.join(":", parts).getBytes()));
        assertNull(openNextDay(instance(SECRET, PASSWORD, true), forged));
    }

    @Test
    void noRememberOptionWithoutAPasswordOrSecret() {
        assertNull(instance("", PASSWORD, true));
        assertNull(RememberDevice.create(SECRET, "", u -> null, true));
    }
}
