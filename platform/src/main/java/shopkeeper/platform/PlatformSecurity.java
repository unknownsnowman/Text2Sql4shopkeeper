package shopkeeper.platform;

import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.oauth2.client.registration.ClientRegistrations;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@Configuration(proxyBeanMethods = false)
class PlatformSecurity {
    @Bean
    SecurityFilterChain applicationSecurity(HttpSecurity http, QueryIdentity identity, Environment env) throws Exception {
        http.authorizeHttpRequests(rules -> rules.anyRequest().permitAll());
        http.formLogin(AbstractHttpConfigurer::disable).httpBasic(AbstractHttpConfigurer::disable);
        if (identity.oidc()) {
            var registration = ClientRegistrations.fromIssuerLocation(env.getRequiredProperty("SHOP_OIDC_ISSUER"))
                .registrationId("shopkeeper")
                .clientId(env.getRequiredProperty("SHOP_OIDC_CLIENT_ID"))
                .clientSecret(env.getRequiredProperty("SHOP_OIDC_CLIENT_SECRET"))
                .redirectUri(env.getRequiredProperty("SHOP_OIDC_REDIRECT_URI"))
                .scope("openid", "profile").build();
            http.oauth2Login(login -> login.clientRegistrationRepository(new InMemoryClientRegistrationRepository(registration))
                .defaultSuccessUrl("/", true));
            http.logout(logout -> logout.logoutSuccessUrl("/"));
            http.csrf(csrf -> csrf.ignoringRequestMatchers("/internal/v1/usage"));
        } else {
            http.csrf(AbstractHttpConfigurer::disable);
        }
        return http.build();
    }
}

@RestController
final class SessionController {
    private final QueryIdentity identity;

    SessionController(QueryIdentity identity) { this.identity = identity; }

    @GetMapping("/api/v1/session")
    Map<String, Object> session(HttpServletRequest request) {
        if (!identity.oidc()) return Map.of("oidc", false);
        var result = new LinkedHashMap<String, Object>();
        result.put("oidc", true);
        result.put("loginUrl", "/oauth2/authorization/shopkeeper");
        if (request.getUserPrincipal() instanceof org.springframework.security.core.Authentication auth) {
            result.put("name", auth.getName());
            var csrf = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
            result.put("csrfHeader", csrf.getHeaderName());
            result.put("csrfToken", csrf.getToken());
            try {
                result.put("regions", identity.require(request).regions());
                result.put("authorized", true);
            } catch (org.springframework.web.server.ResponseStatusException error) {
                if (error.getStatusCode().value() != 403) throw error;
                result.put("authorized", false);
            }
        }
        return result;
    }
}
