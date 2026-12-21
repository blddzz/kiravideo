package io.github.kiravideo.account;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;

import org.springframework.context.annotation.Profile;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Pattern;

@Service
@Profile("!worker")
class AccountService implements UserDetailsService {

    private static final Pattern USERNAME = Pattern.compile("[a-zA-Z0-9_]{3,32}");
    private static final int MIN_PASSWORD_LENGTH = 8;
    private static final int MAX_PASSWORD_BYTES = 72;

    private final AccountMapper accounts;
    private final PasswordEncoder passwordEncoder;

    AccountService(AccountMapper accounts, PasswordEncoder passwordEncoder) {
        this.accounts = accounts;
        this.passwordEncoder = passwordEncoder;
    }

    AccountView register(String username, String password) {
        validateCredentials(username, password);
        AccountRow account = new AccountRow();
        account.username = normalize(username);
        account.passwordHash = passwordEncoder.encode(password);
        try {
            accounts.insert(account);
        } catch (DuplicateKeyException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "用户名已被使用", ex);
        }
        return new AccountView(account.id, account.username);
    }

    @Override
    public UserDetails loadUserByUsername(String username) {
        var query = new QueryWrapper<AccountRow>().eq("username", normalize(username));
        AccountRow account = accounts.selectOne(query);
        if (account == null) {
            throw new UsernameNotFoundException("Account not found");
        }
        return new AccountUser(account);
    }

    static void validateCredentials(String username, String password) {
        if (username == null || !USERNAME.matcher(username).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "用户名须为 3–32 个英文字母、数字或下划线");
        }
        if (password == null
                || password.length() < MIN_PASSWORD_LENGTH
                || password.length() > MAX_PASSWORD_BYTES
                || password.getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "密码至少 8 个字符，且不得超过 72 字节");
        }
    }

    private static String normalize(String username) {
        return username.toLowerCase(Locale.ROOT);
    }

    record AccountView(long id, String username) {}
}
