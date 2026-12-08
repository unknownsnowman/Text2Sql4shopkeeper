package shopkeeper.platform;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.Duration;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.util.UriComponentsBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
    "SHOP_PLATFORM_JDBC_URL=jdbc:h2:mem:oidc;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "management.server.port=-1"
})
@AutoConfigureMockMvc
@AutoConfigureObservability
class OidcLoginTest {
    private static HttpServer provider;
    private static String issuer;
    private static final AtomicReference<String> nonce = new AtomicReference<>();
    private static final AtomicReference<String> agentTrace = new AtomicReference<>();
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;

    @DynamicPropertySource
    static void oidc(DynamicPropertyRegistry registry) throws Exception {
        var key = new RSAKeyGenerator(2048).keyID("local-test").generate();
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        issuer = "http://127.0.0.1:" + provider.getAddress().getPort();
        var json = new ObjectMapper();
        provider.createContext("/.well-known/openid-configuration", exchange ->
            send(exchange, json.writeValueAsBytes(Map.of(
                "issuer", issuer, "authorization_endpoint", issuer + "/authorize",
                "token_endpoint", issuer + "/token", "jwks_uri", issuer + "/jwks",
                "response_types_supported", List.of("code"), "subject_types_supported", List.of("public"),
                "id_token_signing_alg_values_supported", List.of("RS256"),
                "token_endpoint_auth_methods_supported", List.of("client_secret_basic")
            ))));
        provider.createContext("/jwks", exchange ->
            send(exchange, json.writeValueAsBytes(Map.of("keys", List.of(key.toPublicJWK().toJSONObject())))));
        provider.createContext("/token", exchange -> {
            try {
                var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256)
                    .type(JOSEObjectType.JWT).keyID(key.getKeyID()).build(),
                    new JWTClaimsSet.Builder().issuer(issuer).subject("user-a").audience("client")
                        .issueTime(Date.from(Instant.now())).expirationTime(Date.from(Instant.now().plusSeconds(180)))
                        .claim("nonce", nonce.get()).claim("tenant_id", "demo")
                        .claim("roles", List.of("analyst")).claim("regions", List.of("华东")).build());
                jwt.sign(new RSASSASigner(key));
                send(exchange, json.writeValueAsBytes(Map.of("access_token", "local-access",
                    "token_type", "Bearer", "id_token", jwt.serialize())));
            } catch (Exception error) {
                exchange.sendResponseHeaders(500, -1);
                exchange.close();
            }
        });
        provider.createContext("/planner", exchange -> {
            agentTrace.set(exchange.getRequestHeaders().getFirst("traceparent"));
            send(exchange, json.writeValueAsBytes(Map.of("status", "unsupported", "message", "测试")));
        });
        provider.start();
        registry.add("SHOP_OIDC_ISSUER", () -> issuer);
        registry.add("SHOP_OIDC_CLIENT_ID", () -> "client");
        registry.add("SHOP_OIDC_CLIENT_SECRET", () -> "test-client-secret");
        registry.add("SHOP_OIDC_REDIRECT_URI", () -> "http://localhost/login/oauth2/code/shopkeeper");
        registry.add("SHOP_AGENT_URL", () -> issuer + "/planner");
        registry.add("SHOP_AGENT_TOKEN", () -> "agent-test-token");
    }

    private static void send(com.sun.net.httpserver.HttpExchange exchange, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        try (var output = exchange.getResponseBody()) { output.write(body); }
    }

    @AfterAll
    static void stopProvider() {
        if (provider != null) provider.stop(0);
    }

    @Test
    void browserSessionUsesSignedClaimsAndRequiresCsrfOnWrite() throws Exception {
        mvc.perform(get("/api/v1/queries")).andExpect(status().isUnauthorized());
        var start = mvc.perform(get("/oauth2/authorization/shopkeeper")).andExpect(status().is3xxRedirection()).andReturn();
        var redirect = start.getResponse().getRedirectedUrl();
        assertThat(redirect).startsWith(issuer + "/authorize?");
        var params = UriComponentsBuilder.fromUriString(redirect).build().getQueryParams();
        nonce.set(params.getFirst("nonce"));
        var session = (MockHttpSession) start.getRequest().getSession(false);
        var login = mvc.perform(get("/login/oauth2/code/shopkeeper").session(session)
            .param("code", "local-code").param("state", URLDecoder.decode(params.getFirst("state"), StandardCharsets.UTF_8)))
            .andExpect(redirectedUrl("/")).andReturn();
        var loggedIn = (MockHttpSession) login.getRequest().getSession(false);
        var response = mvc.perform(get("/api/v1/session").session(loggedIn)).andExpect(status().isOk())
            .andExpect(jsonPath("$.regions[0]").value("华东")).andReturn();
        var info = mapper.readTree(response.getResponse().getContentAsString());
        mvc.perform(post("/api/v1/queries").session(loggedIn).contentType("application/json").content("{}"))
            .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/queries").session(loggedIn).contentType("application/json").content("{}")
            .header(info.path("csrfHeader").asText(), info.path("csrfToken").asText()))
            .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/queries").session(loggedIn)).andExpect(status().isOk());
        mvc.perform(post("/api/v1/queries").session(loggedIn).contentType("application/json")
            .content("{\"query\":\"查销量\"}")
            .header(info.path("csrfHeader").asText(), info.path("csrfToken").asText()))
            .andExpect(status().isAccepted());
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
            assertThat(agentTrace.get()).matches("00-[0-9a-f]{32}-[0-9a-f]{16}-0[01]"));
    }
}
