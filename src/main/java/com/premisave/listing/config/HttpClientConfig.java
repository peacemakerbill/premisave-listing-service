package com.premisave.listing.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;

/**
 * General-purpose HTTP client configuration.
 *
 * CurrencyService (Frankfurter calls) needs an HTTP client. It uses RestClient, the current Spring client, because
 * RestTemplate and RestTemplateBuilder are deprecated. The client has explicit connect and read timeouts, so a slow
 * upstream cannot hold a request thread indefinitely.
 *
 * RestClient.Builder is provided by spring-boot-starter-restclient, see pom.xml.
 */
@Configuration
public class HttpClientConfig {

    @Bean
    RestClient restClient(RestClient.Builder builder) {
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofSeconds(10));
        return builder.requestFactory(requestFactory).build();
    }
}
