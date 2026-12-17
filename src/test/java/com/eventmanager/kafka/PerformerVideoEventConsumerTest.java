package com.eventmanager.kafka;

import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.support.Acknowledgment;

/**
 * The ADD/DELETE handlers only log today (see the TODOs in the consumer), so these tests pin the
 * acknowledgement contract: every handled or unknown operation is acknowledged, and a failure while
 * handling leaves the message unacknowledged so it is redelivered.
 */
@ExtendWith(MockitoExtension.class)
class PerformerVideoEventConsumerTest {

  @Mock private Acknowledgment ack;

  private final PerformerVideoEventConsumer consumer = new PerformerVideoEventConsumer();

  private static ConsumerRecord<String, VideoEvent> record(String operation) {
    return new ConsumerRecord<>(
        PerformerVideoEventPublisher.TOPIC, 0, 5L, "7", new VideoEvent(operation, 7L, 99L));
  }

  @Test
  void consume_add_acknowledges() {
    consumer.consume(record("ADD"), ack);

    verify(ack).acknowledge();
  }

  @Test
  void consume_delete_acknowledges() {
    consumer.consume(record("DELETE"), ack);

    verify(ack).acknowledge();
  }

  @Test
  void consume_unknownOperation_isLoggedAndStillAcknowledged() {
    consumer.consume(record("RENAME"), ack);

    verify(ack).acknowledge();
  }

  @Test
  void consume_failureWhileHandling_doesNotAcknowledge() {
    // A null operation makes the switch throw inside the try block.
    consumer.consume(record(null), ack);

    verify(ack, never()).acknowledge();
  }
}
