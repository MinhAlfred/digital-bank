package thitkho.corebankingservice.security;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import thitkho.corebankingservice.common.constant.LedgerConstants;
import thitkho.corebankingservice.common.exception.BusinessException;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LedgerPostingAuthorizationTest {
    private final LedgerPostingAuthorization ledgerPostingAuthorization = new LedgerPostingAuthorization();

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void authorizedJwt_usesTokenSubjectRatherThanOverriddenAuthenticationName() {
        Jwt jwt = Jwt.withTokenValue("test-token").header("alg", "HS256").subject("trusted-service").build();
        Authentication authentication = new JwtAuthenticationToken(jwt,
                List.of(new SimpleGrantedAuthority(LedgerConstants.POSTING_AUTHORITY)), "different-name");
        SecurityContextHolder.getContext().setAuthentication(authentication);

        assertThat(ledgerPostingAuthorization.requirePostingActor()).isEqualTo("trusted-service");
    }

    @ParameterizedTest
    @ValueSource(strings = {"MISSING", "ANONYMOUS", "NON_JWT", "UNAUTHENTICATED_JWT", "MISSING_SUBJECT", "NO_SCOPE"})
    void untrustedOrUnprivilegedContext_isDenied(String scenario) {
        List<SimpleGrantedAuthority> authorities = List.of(new SimpleGrantedAuthority(LedgerConstants.POSTING_AUTHORITY));
        Jwt jwt = Jwt.withTokenValue("test-token").header("alg", "HS256").claim("aud", "test")
                .claim("sub", "MISSING_SUBJECT".equals(scenario) ? " " : "trusted-service").build();
        Authentication authentication = switch (scenario) {
            case "MISSING" -> null;
            case "ANONYMOUS" -> new AnonymousAuthenticationToken("test", "anonymous", authorities);
            case "NON_JWT" -> UsernamePasswordAuthenticationToken.authenticated("pretend-service", "unused", authorities);
            case "UNAUTHENTICATED_JWT" -> new JwtAuthenticationToken(jwt);
            case "NO_SCOPE" -> new JwtAuthenticationToken(jwt, List.of());
            default -> new JwtAuthenticationToken(jwt, authorities);
        };
        SecurityContextHolder.getContext().setAuthentication(authentication);

        assertThatThrownBy(ledgerPostingAuthorization::requirePostingActor)
                .isInstanceOfSatisfying(BusinessException.class, exception -> assertThat(exception.getErrorCode())
                        .isEqualTo("NO_SCOPE".equals(scenario) ? "ACCESS_DENIED" : "UNAUTHENTICATED"));
    }
}
