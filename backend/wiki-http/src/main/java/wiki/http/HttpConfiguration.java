package wiki.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import wiki.http.application.port.SharedWikiS2Port;
import wiki.http.security.BearerAuthenticationFilter;
import wiki.http.security.HmacTokenService;
import wiki.http.web.RequestPolicyFilter;

@Configuration
public class HttpConfiguration {
    @Bean JsonNode openApiContract(ObjectMapper mapper) throws IOException {
        try (InputStream input = HttpConfiguration.class.getResourceAsStream("/wiki-contract/openapi.json")) {
            if (input == null) throw new IOException("embedded OpenAPI contract is unavailable");
            return mapper.readTree(input);
        }
    }
    @Bean FilterRegistrationBean<RequestPolicyFilter> requestPolicyFilter(ObjectMapper mapper) {
        var registration = new FilterRegistrationBean<>(new RequestPolicyFilter(mapper));
        registration.setOrder(-200); registration.addUrlPatterns("/*"); return registration;
    }
    @Bean FilterRegistrationBean<BearerAuthenticationFilter> bearerFilter(HmacTokenService tokens, SharedWikiS2Port service, ObjectMapper mapper) {
        var registration = new FilterRegistrationBean<>(new BearerAuthenticationFilter(tokens, service, mapper));
        registration.setOrder(-100); registration.addUrlPatterns("/*"); return registration;
    }
}
