package com.eventmanager.kafka;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Runs {@code publish} synchronously ({@code @Async} needs a Spring proxy). The exhausted-retries
 * path isn't tested: 10 attempts with exponential backoff take about 10 seconds.
 */
@ExtendWith(MockitoExtension.class)
class PerformerVideoEventPublisherTest {

  private static final VideoEvent EVENT = new VideoEvent("ADD", 7L, 99L);

  @Mock private KafkaTemplate<String, VideoEvent> kafkaTemplate;

  private PerformerVideoEventPublisher publisherWith(KafkaTemplate<String, VideoEvent> template) {
    PerformerVideoEventPublisher publisher = new PerformerVideoEventPublisher();
    ReflectionTestUtils.setField(publisher, "kafkaTemplate", template);
    return publisher;
  }

  @Test
  void publish_noKafkaTemplate_isANoOp() {
    assertThatCode(() -> publisherWith(null).publish(EVENT)).doesNotThrowAnyException();
  }

  @Test
  void publish_sendsToTheTopicKeyedByPerformerId() {
    when(kafkaTemplate.send(PerformerVideoEventPublisher.TOPIC, "7", EVENT))
        .thenReturn(CompletableFuture.completedFuture(null));

    publisherWith(kafkaTemplate).publish(EVENT);

    verify(kafkaTemplate).send("performer-video-events", "7", EVENT);
  }

  @Test
  void publish_failedSend_isRetriedUntilItSucceeds() {
    CompletableFuture<SendResult<String, VideoEvent>> failed =
        CompletableFuture.failedFuture(new IllegalStateException("broker down"));
    when(kafkaTemplate.send(PerformerVideoEventPublisher.TOPIC, "7", EVENT))
        .thenReturn(failed)
        .thenReturn(CompletableFuture.completedFuture(null));

    assertThatCode(() -> publisherWith(kafkaTemplate).publish(EVENT)).doesNotThrowAnyException();

    verify(kafkaTemplate, times(2)).send(PerformerVideoEventPublisher.TOPIC, "7", EVENT);
  }
}
