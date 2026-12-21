package com.example.kite_connect_test.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.LockedException;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
import org.springframework.security.web.authentication.SavedRequestAwareAuthenticationSuccessHandler;
import org.springframework.security.web.authentication.SimpleUrlAuthenticationFailureHandler;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.util.matcher.AnyRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;

/**
 * One user may log in to the page and the API. The username comes from KITE_UI_USERNAME (default kg) and the
 * password from KITE_UI_PASSWORD, both read from Parameter Store on EC2. With no password set, nobody can log
 * in, but trading still runs. Five wrong passwords from one IP lock that IP out for 15 minutes. The login page has a
 * "Remember me" box that keeps that one browser logged in for 30 days (see {@link RememberDevice}).
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private static final Logger log = LoggerFactory.getLogger(SecurityConfig.class);

    /** API calls get a plain 401 instead of the login page; the Kite login and callback are browser visits. */
    private static final RequestMatcher API_CALL = request -> {
        String path = request.getRequestURI();
        if (path.equals("/api/strategy/login") || path.equals("/api/strategy/callback")) return false;
        return path.startsWith("/api/") || path.startsWith("/ws/");
    };

    @Bean
    public LoginAttempts loginAttempts(@Value("${ui.login.max-failures:5}") int maxFailures,
                                       @Value("${ui.login.lock-minutes:15}") long lockMinutes) {
        return new LoginAttempts(maxFailures, Duration.ofMinutes(lockMinutes), Clock.systemUTC());
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public UserDetailsService userDetailsService(@Value("${ui.login.username:}") String username,
                                                 @Value("${ui.login.password:}") String password,
                                                 PasswordEncoder encoder) {
        String name = username == null || username.isBlank() ? "kg" : username.trim();
        if (password == null || password.isBlank()) {
            log.warn("No KITE_UI_PASSWORD set: the page and the API stay locked to everyone. Trading still runs.");
            return u -> { throw new UsernameNotFoundException("no login configured"); };
        }
        log.info("Page login is on for user {}", name);
        return new InMemoryUserDetailsManager(
                User.withUsername(name).password(encoder.encode(password)).roles("OWNER").build());
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http, LoginAttempts attempts, UserDetailsService users,
                                                   @Value("${kite.api.secret:}") String apiSecret,
                                                   @Value("${ui.login.password:}") String password,
                                                   @Value("${server.ssl.enabled:false}") boolean https) throws Exception {
        SimpleUrlAuthenticationFailureHandler toLoginError = new SimpleUrlAuthenticationFailureHandler("/login?error");
        SavedRequestAwareAuthenticationSuccessHandler toWhereYouWere = new SavedRequestAwareAuthenticationSuccessHandler();
        toWhereYouWere.setDefaultTargetUrl("/index.html");

        http
            .authorizeHttpRequests(a -> a
                    .requestMatchers("/login", "/error", "/favicon.ico").permitAll()
                    .anyRequest().authenticated())
            .formLogin(f -> f
                    .successHandler((request, response, authentication) -> {
                        attempts.succeeded(request.getRemoteAddr());
                        toWhereYouWere.onAuthenticationSuccess(request, response, authentication);
                    })
                    .failureHandler((request, response, exception) -> {
                        String ip = request.getRemoteAddr();
                        if (attempts.failed(ip)) {
                            log.warn("Login locked for IP {} after too many wrong passwords", ip);
                        } else {
                            log.warn("Wrong login from IP {}", ip);
                        }
                        toLoginError.onAuthenticationFailure(request, response, exception);
                    }))
            .logout(l -> l.logoutSuccessUrl("/login?logout"))
            // The page's fetch calls send no CSRF token. The session cookie is SameSite=Lax instead, so another
            // site can't make your browser POST to this app with your login.
            .csrf(c -> c.disable())
            .exceptionHandling(e -> e
                    .defaultAuthenticationEntryPointFor(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED), API_CALL)
                    .defaultAuthenticationEntryPointFor(new LoginUrlAuthenticationEntryPoint("/login"), AnyRequestMatcher.INSTANCE))
            .addFilterBefore(new LockoutFilter(attempts, toLoginError), UsernamePasswordAuthenticationFilter.class);

        RememberDevice remember = RememberDevice.create(apiSecret, password, users, https);
        if (remember != null) {
            http.rememberMe(r -> r.rememberMeServices(remember).key(remember.getKey()));
            log.info("Login page offers 'Remember me' for {} days", RememberDevice.VALID_FOR.toDays());
        }
        return http.build();
    }

    /** Turns away login tries from a locked IP before the password is even checked. */
    static final class LockoutFilter extends OncePerRequestFilter {
        private final LoginAttempts attempts;
        private final SimpleUrlAuthenticationFailureHandler failureHandler;

        LockoutFilter(LoginAttempts attempts, SimpleUrlAuthenticationFailureHandler failureHandler) {
            this.attempts = attempts;
            this.failureHandler = failureHandler;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            if ("POST".equals(request.getMethod()) && "/login".equals(request.getRequestURI())) {
                long millis = attempts.lockedForMillis(request.getRemoteAddr());
                if (millis > 0) {
                    long minutes = Math.max(1, (millis + 59_999) / 60_000);
                    failureHandler.onAuthenticationFailure(request, response, new LockedException(
                            "Too many wrong passwords. Try again in " + minutes + " minute" + (minutes == 1 ? "" : "s") + "."));
                    return;
                }
            }
            chain.doFilter(request, response);
        }
    }
}
