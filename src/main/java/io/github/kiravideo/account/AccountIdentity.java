package io.github.kiravideo.account;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.server.ResponseStatusException;

import java.security.Principal;

public final class AccountIdentity {

    private AccountIdentity() {}

    public static Long userId(Principal principal) {
        if (principal instanceof Authentication authentication
                && authentication.isAuthenticated()
                && authentication.getPrincipal() instanceof AccountUser user) {
            return user.id();
        }
        return null;
    }

    public static long requireUserId(Principal principal) {
        Long userId = userId(principal);
        if (userId == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录");
        }
        return userId;
    }
}
