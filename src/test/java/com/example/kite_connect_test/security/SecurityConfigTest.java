package com.example.kite_connect_test.security;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import jakarta.servlet.http.Cookie;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"kite.api.key=test-key", "kite.api.secret=test-secret",
        "ui.login.username=kg", "ui.login.password=correct horse battery"})
@AutoConfigureMockMvc
class SecurityConfigTest {

    @Autowired
    MockMvc mvc;

    private static MockHttpServletRequestBuilder login(String password, String ip) {
        return post("/login").param("username", "kg").param("password", password)
                .with(r -> { r.setRemoteAddr(ip); return r; });
    }

    @Test
    void pageAndKiteLoginSendYouToTheLoginPage() throws Exception {
        mvc.perform(get("/index.html")).andExpect(status().is3xxRedirection()).andExpect(redirectedUrlPattern("**/login"));
        mvc.perform(get("/api/strategy/login")).andExpect(status().is3xxRedirection()).andExpect(redirectedUrlPattern("**/login"));
        mvc.perform(get("/api/strategy/callback").param("request_token", "x"))
                .andExpect(status().is3xxRedirection()).andExpect(redirectedUrlPattern("**/login"));
        mvc.perform(get("/login")).andExpect(status().isOk());
    }

    @Test
    void apiCallsWithoutLoginGet401AndChangeNothing() throws Exception {
        mvc.perform(get("/api/momentum/status")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/momentum/live").param("enabled", "true")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/strategy/exit-all-trades")).andExpect(status().isUnauthorized());
        mvc.perform(get("/ws/info")).andExpect(status().isUnauthorized());
    }

    @Test
    void rightPasswordLogsInAndOpensTheApi() throws Exception {
        MockHttpSession session = (MockHttpSession) mvc.perform(login("correct horse battery", "10.0.0.1"))
                .andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/index.html"))
                .andReturn().getRequest().getSession();
        mvc.perform(get("/api/momentum/status").session(session)).andExpect(status().isOk());
        mvc.perform(get("/logout").session(session)).andExpect(redirectedUrl("/login?logout"));
        mvc.perform(get("/api/momentum/status").session(session)).andExpect(status().isUnauthorized());
    }

    @Test
    void afterKiteLoginTheCallbackIsReplayedOnceYouSignIn() throws Exception {
        MockHttpSession session = new MockHttpSession();
        mvc.perform(get("/api/strategy/login").session(session)).andExpect(redirectedUrlPattern("**/login"));
        mvc.perform(login("correct horse battery", "10.0.0.2").session(session))
                .andExpect(redirectedUrlPattern("**/api/strategy/login*"));
    }

    @Test
    void fiveWrongPasswordsLockThatIpEvenForTheRightOne() throws Exception {
        for (int i = 0; i < 5; i++) {
            mvc.perform(login("wrong", "10.9.9.9")).andExpect(redirectedUrl("/login?error"));
        }
        mvc.perform(login("correct horse battery", "10.9.9.9")).andExpect(redirectedUrl("/login?error"));
        mvc.perform(login("correct horse battery", "10.9.9.10")).andExpect(redirectedUrl("/index.html"));
    }

    @Test
    void rememberMeKeepsThisBrowserLoggedInWithoutASessionUntilLogout() throws Exception {
        mvc.perform(get("/login")).andExpect(content().string(containsString("name='remember-me'")));

        Cookie remembered = mvc.perform(login("correct horse battery", "10.0.0.3").param("remember-me", "on"))
                .andExpect(redirectedUrl("/index.html")).andReturn().getResponse().getCookie("remember-me");
        assertNotNull(remembered);

        // no session, only the cookie: as on the next day's instance
        mvc.perform(get("/api/momentum/status").cookie(remembered)).andExpect(status().isOk());

        Cookie cleared = mvc.perform(get("/logout").cookie(remembered)).andReturn().getResponse().getCookie("remember-me");
        assertNotNull(cleared);
        assertEquals(0, cleared.getMaxAge());
    }
}
