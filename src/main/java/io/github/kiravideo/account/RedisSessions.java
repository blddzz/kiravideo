package io.github.kiravideo.account;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.session.data.redis.config.annotation.web.http.EnableRedisHttpSession;
import org.springframework.session.web.http.CookieSerializer;
import org.springframework.session.web.http.DefaultCookieSerializer;

@Configuration(proxyBeanMethods = false)
@Profile("!worker")
@ConditionalOnProperty(prefix = "kiravideo.features", name = "redis-session", havingValue = "true")
@EnableRedisHttpSession(redisNamespace = "kiravideo:session")
class RedisSessions {

    @Bean
    CookieSerializer sessionCookie(
            @Value("${server.servlet.session.cookie.name:JSESSIONID}") String name) {
        var cookie = new DefaultCookieSerializer();
        cookie.setCookieName(name);
        cookie.setUseHttpOnlyCookie(true);
        cookie.setSameSite("Lax");
        cookie.setCookiePath("/");
        return cookie;
    }
}
