package io.github.kiravideo.account;

import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;

import java.io.Serial;
import java.util.List;

final class AccountUser extends User {
    @Serial private static final long serialVersionUID = 1L;

    private final long id;

    AccountUser(AccountRow account) {
        super(
                account.username,
                account.passwordHash,
                List.of(new SimpleGrantedAuthority("ROLE_USER")));
        this.id = account.id;
    }

    long id() {
        return id;
    }
}
