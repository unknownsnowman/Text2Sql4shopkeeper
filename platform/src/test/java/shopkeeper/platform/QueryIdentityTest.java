package shopkeeper.platform;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class QueryIdentityTest {
    @Test
    void oidcScopeRequiresTenantRoleAndConfiguredRegions() {
        var identity = new QueryIdentity(new MockEnvironment()
            .withProperty("SHOP_OIDC_ISSUER", "https://issuer.example")
            .withProperty("SHOP_ALLOWED_REGIONS", "华东,华北")
            .withProperty("SHOP_API_TOKEN", "legacy"));
        var request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer legacy");
        assertThatThrownBy(() -> identity.require(request))
            .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED));

        var auth = mock(Authentication.class);
        var user = mock(OidcUser.class);
        request.setUserPrincipal(auth);
        when(auth.getPrincipal()).thenReturn(user);
        when(user.getClaimAsString("tenant_id")).thenReturn("demo");
        when(user.getSubject()).thenReturn("user-1");
        when(user.getClaimAsStringList("roles")).thenReturn(List.of("analyst"));
        when(user.getClaimAsStringList("regions")).thenReturn(List.of("华东", "西南"));
        assertThat(identity.require(request).regions()).containsExactly("华东");
        String alice = identity.require(request).owner();
        when(user.getSubject()).thenReturn("user-2");
        assertThat(identity.require(request).owner()).isNotEqualTo(alice);
        when(user.getClaimAsString("tenant_id")).thenReturn("another-tenant");
        assertThatThrownBy(() -> identity.require(request))
            .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
    }
}
