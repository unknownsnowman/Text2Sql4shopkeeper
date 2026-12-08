package shopkeeper.platform;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
final class QueryIdentity {
    record Access(String owner, String name, List<String> regions) {}

    private final boolean oidc;
    private final String token;
    private final String localUser;
    private final String tenant;
    private final List<String> regions;

    QueryIdentity(Environment env) {
        oidc = !env.getProperty("SHOP_OIDC_ISSUER", "").isBlank();
        token = env.getProperty("SHOP_API_TOKEN", "");
        localUser = env.getProperty("SHOP_PRINCIPAL", "demo");
        tenant = env.getProperty("SHOP_TENANT_ID", "demo");
        regions = Arrays.stream(env.getProperty("SHOP_ALLOWED_REGIONS", "华东,华南,华北,华中,西南")
            .split(",")).map(String::strip).filter(s -> !s.isBlank()).distinct().toList();
    }

    boolean oidc() { return oidc; }
    List<String> configuredRegions() { return regions; }

    Access require(HttpServletRequest request) {
        if (oidc) {
            if (!(request.getUserPrincipal() instanceof Authentication auth)
                || !(auth.getPrincipal() instanceof OidcUser user)) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
            }
            var roles = user.getClaimAsStringList("roles");
            var granted = user.getClaimAsStringList("regions");
            if (!tenant.equals(user.getClaimAsString("tenant_id")) || roles == null
                || roles.stream().noneMatch(Set.of("analyst", "admin")::contains)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            }
            var scope = granted == null ? List.<String>of() : regions.stream().filter(granted::contains).toList();
            if (scope.isEmpty()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            return new Access(owner(user.getIssuer() + "|" + user.getSubject()), user.getName(), scope);
        }
        var supplied = request.getHeader("Authorization");
        if (token.isBlank() || supplied == null || !MessageDigest.isEqual(
                ("Bearer " + token).getBytes(StandardCharsets.UTF_8), supplied.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        if (regions.isEmpty()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return new Access(owner("local|" + tenant + "|" + localUser), localUser, regions);
    }

    private String owner(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }
}
