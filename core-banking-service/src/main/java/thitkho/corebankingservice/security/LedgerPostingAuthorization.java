package thitkho.corebankingservice.security;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import thitkho.corebankingservice.common.constant.LedgerConstants;
import thitkho.corebankingservice.common.exception.BusinessException;
import thitkho.corebankingservice.common.exception.ErrorCode;

/** Reads identity only from the backend's authenticated context, including on replay. */
@Component
public class LedgerPostingAuthorization {
    public String requirePostingActor() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (!(authentication instanceof JwtAuthenticationToken jwtAuthenticationToken)
                || !authentication.isAuthenticated()) {
            throw new BusinessException(ErrorCode.UNAUTHENTICATED);
        }
        if (authentication.getAuthorities().stream()
                .noneMatch(authority -> LedgerConstants.POSTING_AUTHORITY.equals(authority.getAuthority()))) {
            throw new BusinessException(ErrorCode.ACCESS_DENIED);
        }
        String subject = jwtAuthenticationToken.getToken().getSubject();
        if (subject == null || subject.isBlank() || subject.length() > LedgerConstants.MAX_ACTOR_LENGTH) {
            throw new BusinessException(ErrorCode.UNAUTHENTICATED);
        }
        return subject;
    }
}
