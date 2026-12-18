package com.example.kite_connect_test.security;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** With no password in Parameter Store the app still starts, and nobody gets in. */
@SpringBootTest(properties = {"kite.api.key=test-key", "kite.api.secret=test-secret", "ui.login.password="})
@AutoConfigureMockMvc
class NoPasswordSecurityTest {

    @Autowired
    MockMvc mvc;

    @Test
    void nobodyCanLogIn() throws Exception {
        mvc.perform(post("/login").param("username", "kg").param("password", ""))
                .andExpect(redirectedUrl("/login?error"));
        mvc.perform(post("/login").param("username", "user").param("password", "password"))
                .andExpect(redirectedUrl("/login?error"));
        mvc.perform(get("/api/momentum/status")).andExpect(status().isUnauthorized());
    }
}
