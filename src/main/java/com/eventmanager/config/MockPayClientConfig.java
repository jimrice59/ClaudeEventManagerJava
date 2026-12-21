package com.eventmanager.config;

import com.eventmanager.payment.PaymentServiceProperties;
import com.eventmanager.payment.mockpay.api.PaymentsApi;
import com.eventmanager.payment.mockpay.api.RefundsApi;
import com.eventmanager.payment.mockpay.invoker.ApiClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * Builds the MockPay REST clients used to charge for tickets and refund cancellations (see {@code
 * com.eventmanager.payment.PaymentServiceClient} and docs/payment-service-integration.md). {@link
 * PaymentsApi}, {@link RefundsApi} and {@link ApiClient} are generated at build time from {@code
 * api-specs/mockpay/openapi.json} by openapi-generator-maven-plugin. Both APIs share one {@link
 * ApiClient}, so they share the base URL, API key and timeouts.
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
  public ApiClient mockPayApiClient() {
    SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
    requestFactory.setConnectTimeout(properties.getConnectTimeout());
    requestFactory.setReadTimeout(properties.getDeadline());

    ObjectMapper mapper = ApiClient.createDefaultObjectMapper(null);
    RestClient restClient =
        ApiClient.buildRestClientBuilder(mapper).requestFactory(requestFactory).build();
    ApiClient apiClient = new ApiClient(restClient, mapper, ApiClient.createDefaultDateFormat());
    apiClient.setBasePath(properties.getBaseUrl());
    apiClient.setBearerToken(properties::getApiKey);
    return apiClient;
  }

  @Bean
  public PaymentsApi mockPayPaymentsApi(ApiClient mockPayApiClient) {
    return new PaymentsApi(mockPayApiClient);
  }

  @Bean
  public RefundsApi mockPayRefundsApi(ApiClient mockPayApiClient) {
    return new RefundsApi(mockPayApiClient);
  }
}
