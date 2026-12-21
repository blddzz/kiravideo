package io.github.kiravideo.account;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;

@RestController
@RequestMapping("/api/auth")
@Profile("!worker")
class AccountController {

    private final AccountService accounts;
    private final UserSessionLifecycle sessions;

    AccountController(AccountService accounts, UserSessionLifecycle sessions) {
        this.accounts = accounts;
        this.sessions = sessions;
    }

    @PostMapping(path = "/register", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    AccountService.AccountView register(@RequestBody Credentials credentials) {
        return accounts.register(credentials.username(), credentials.password());
    }

    @PostMapping(path = "/login", consumes = MediaType.APPLICATION_JSON_VALUE)
    AccountService.AccountView login(
            @RequestBody Credentials credentials,
            HttpServletRequest request,
            HttpServletResponse response) {
        return sessions.login(credentials.username(), credentials.password(), request, response);
    }

    @GetMapping("/me")
    ResponseEntity<?> me(Principal principal, CsrfToken csrfToken) {
        csrfToken.getToken();
        Long userId = AccountIdentity.userId(principal);
        if (userId == null) {
            return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body("null");
        }
        return ResponseEntity.ok(new AccountService.AccountView(userId, principal.getName()));
    }

    private record Credentials(String username, String password) {

        @Override
        public String toString() {
            return "Credentials";
        }
    }
}
