package wiki.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import wiki.http.application.port.TokenSecretProvider;
import wiki.http.security.HmacTokenService;

/** HTTP module configuration only. The executable composition root lives in wiki-service. */
@Configuration
public class SharedWikiHttpApplication {
    @Bean HmacTokenService hmacTokenService(ObjectMapper mapper, TokenSecretProvider secrets) { return new HmacTokenService(mapper, secrets); }
}
