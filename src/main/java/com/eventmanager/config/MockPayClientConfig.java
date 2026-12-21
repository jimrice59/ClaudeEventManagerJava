package com.eventmanager.config;

import com.eventmanager.payment.PaymentServiceProperties;
import com.eventmanager.payment.mockpay.api.PaymentsApi;
import com.eventmanager.payment.mockpay.invoker.ApiClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * Builds the MockPay REST client used to charge for tickets (see {@code
 * com.eventmanager.payment.PaymentServiceClient} and docs/payment-service-integration.md). {@link
 * PaymentsApi} and {@link ApiClient} are generated at build time from {@code
 * api-specs/mockpay/openapi.json} by openapi-generator-maven-plugin.
 *
 * <p>Creating these beans opens no connection, so the app (and the test profile) starts without a
 * payment service running. {@code payment-service.connect-timeout} bounds connecting; {@code
 * payment-service.deadline} bounds waiting for the response (the read timeout).
 */
@Configuration
@RequiredArgsConstructor
public class MockPayClientConfig {

  private final PaymentServiceProperties properties;

  @Bean
  public PaymentsApi mockPayPaymentsApi() {
    SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
    requestFactory.setConnectTimeout(properties.getConnectTimeout());
    requestFactory.setReadTimeout(properties.getDeadline());

    ObjectMapper mapper = ApiClient.createDefaultObjectMapper(null);
    RestClient restClient =
        ApiClient.buildRestClientBuilder(mapper).requestFactory(requestFactory).build();
    ApiClient apiClient = new ApiClient(restClient, mapper, ApiClient.createDefaultDateFormat());
    apiClient.setBasePath(properties.getBaseUrl());
    apiClient.setBearerToken(properties::getApiKey);
    return new PaymentsApi(apiClient);
  }
}
