package us.dot.its.jpo.ode.codec.ffmlib;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Conditional;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Component;
import us.dot.its.jpo.ode.codec.ffmlib.FfmlibDecodeService.PreparedDecodedMessage;
import us.dot.its.jpo.ode.codec.ffmlib.FfmlibOutputPublisher.PublicationOutcome;
import us.dot.its.jpo.ode.kafka.listeners.json.RawEncodedJsonService;
import us.dot.its.jpo.ode.kafka.topics.RawEncodedJsonTopics;
import us.dot.its.jpo.ode.uper.SupportedMessageType;

/** Consumes durable raw UDP records, confirms decoded JSON or quarantine, then commits the input. */
@Component
@Slf4j
@Conditional(FfmlibUdpRoutingConditions.RawTopic.class)
public class FfmlibRawJsonListener implements HealthIndicator {

  private static final int MAX_PUBLISH_ATTEMPTS = 3;
  private static final long QUARANTINE_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(10);
  private static final long RETRY_DELAY_MILLIS = 25;
  private static final Duration PUBLISH_CONFIRMATION_BUDGET = Duration.ofSeconds(30);

  private final RawEncodedJsonService rawService;
  private final FfmlibDecodeService decoder;
  private final FfmlibOutputPublisher output;
  private final KafkaTemplate<String, String> quarantineProducer;
  private final RawEncodedJsonTopics topics;
  private final FfmlibCommitTracker commitTracker;
  private final Timer rawAgeTimer;
  private final Timer parseTimer;
  private final long publishConfirmationBudgetNanos;
  private final long quarantineTimeoutNanos;
  private final MeterRegistry meters;
  private final int infrastructureHaltThreshold;
  private final Map<String, String> unhealthyListeners = new ConcurrentHashMap<>();
  private final Map<String, String> stoppedListeners = new ConcurrentHashMap<>();
  private final Map<TopicPartition, AtomicInteger> consecutiveInfrastructureFailures =
      new ConcurrentHashMap<>();
  private final Map<SupportedMessageType, Counter> infrastructureQuarantines =
      new ConcurrentHashMap<>();
  private final Map<String, Counter> rejectedQuarantines = new ConcurrentHashMap<>();
  // Sends that were still unresolved when their record's confirmation timed out, at most one per
  // input partition. A redelivery of that record waits for the earlier send instead of sending
  // again, so a Kafka outage does not queue several copies of the same record.
  private final Map<TopicPartition, PendingSend<PublicationOutcome>> pendingOutputs =
      new ConcurrentHashMap<>();
  private final Map<TopicPartition, PendingSend<SendResult<String, String>>> pendingQuarantines =
      new ConcurrentHashMap<>();
  private volatile boolean startupComplete;

  /**
   * Creates the durable raw-message listener.
   *
   * @param rawService parses the established raw JSON contract
   * @param decoder prepares native decoding and output metadata
   * @param output confirms decoded JSON publication
   * @param quarantineProducer confirms dead-letter publication
   * @param topics configured raw topic names
   * @param commitTracker tracks in-flight offset commits
   * @param meters metric registry
   * @param properties FFM halt settings
   */
  @Autowired
  public FfmlibRawJsonListener(RawEncodedJsonService rawService, FfmlibDecodeService decoder,
      FfmlibOutputPublisher output,
      @org.springframework.beans.factory.annotation.Qualifier("ffmlibOutputKafkaTemplate")
      KafkaTemplate<String, String> quarantineProducer,
      RawEncodedJsonTopics topics, FfmlibCommitTracker commitTracker, MeterRegistry meters,
      FfmlibProperties properties) {
    this(rawService, decoder, output, quarantineProducer, topics, commitTracker, meters,
        PUBLISH_CONFIRMATION_BUDGET, properties);
  }

  FfmlibRawJsonListener(RawEncodedJsonService rawService, FfmlibDecodeService decoder,
      FfmlibOutputPublisher output, KafkaTemplate<String, String> quarantineProducer,
      RawEncodedJsonTopics topics, FfmlibCommitTracker commitTracker, MeterRegistry meters) {
    this(rawService, decoder, output, quarantineProducer, topics, commitTracker, meters,
        PUBLISH_CONFIRMATION_BUDGET, new FfmlibProperties());
  }

  FfmlibRawJsonListener(RawEncodedJsonService rawService, FfmlibDecodeService decoder,
      FfmlibOutputPublisher output, KafkaTemplate<String, String> quarantineProducer,
      RawEncodedJsonTopics topics, FfmlibCommitTracker commitTracker, MeterRegistry meters,
      Duration publishConfirmationBudget) {
    this(rawService, decoder, output, quarantineProducer, topics, commitTracker, meters,
        publishConfirmationBudget, new FfmlibProperties());
  }

  FfmlibRawJsonListener(RawEncodedJsonService rawService, FfmlibDecodeService decoder,
      FfmlibOutputPublisher output, KafkaTemplate<String, String> quarantineProducer,
      RawEncodedJsonTopics topics, FfmlibCommitTracker commitTracker, MeterRegistry meters,
      Duration publishConfirmationBudget, FfmlibProperties properties) {
    this.rawService = rawService;
    this.decoder = decoder;
    this.output = output;
    this.quarantineProducer = quarantineProducer;
    this.topics = topics;
    this.commitTracker = commitTracker;
    this.meters = meters;
    this.publishConfirmationBudgetNanos = publishConfirmationBudget.toNanos();
    this.quarantineTimeoutNanos = Math.min(QUARANTINE_TIMEOUT_NANOS,
        publishConfirmationBudgetNanos);
    this.infrastructureHaltThreshold = Math.max(1, properties.getInfrastructureHaltThreshold());
    this.rawAgeTimer = Timer.builder("ode.ffmlib.raw.record.age")
        .description("Millisecond-quantized Kafka CreateTime to listener-entry age")
        .minimumExpectedValue(Duration.ofMillis(1)).publishPercentileHistogram().register(meters);
    this.parseTimer = Timer.builder("ode.ffmlib.decode.stage")
        .tag("stage", "parse").minimumExpectedValue(Duration.ofNanos(1_000))
        .publishPercentileHistogram().register(meters);
  }

  @KafkaListener(id = "RawEncodedBSMJsonRouter", groupId = "RawEncodedBSMJsonRouter",
      topics = "${ode.kafka.topics.raw-encoded-json.bsm}",
      containerFactory = "ffmlibKafkaListenerContainerFactory", autoStartup = "false")
  public void bsm(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
    consume(SupportedMessageType.BSM, "RawEncodedBSMJsonRouter", record, acknowledgment);
  }

  @KafkaListener(id = "RawEncodedSPATJsonRouter", groupId = "RawEncodedSPATJsonRouter",
      topics = "${ode.kafka.topics.raw-encoded-json.spat}",
      containerFactory = "ffmlibKafkaListenerContainerFactory", autoStartup = "false")
  public void spat(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
    consume(SupportedMessageType.SPAT, "RawEncodedSPATJsonRouter", record, acknowledgment);
  }

  @KafkaListener(id = "RawEncodedMAPJsonRouter", groupId = "RawEncodedMAPJsonRouter",
      topics = "${ode.kafka.topics.raw-encoded-json.map}",
      containerFactory = "ffmlibKafkaListenerContainerFactory", autoStartup = "false")
  public void map(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
    consume(SupportedMessageType.MAP, "RawEncodedMAPJsonRouter", record, acknowledgment);
  }

  @KafkaListener(id = "RawEncodedTIMJsonRouter", groupId = "RawEncodedTIMJsonRouter",
      topics = "${ode.kafka.topics.raw-encoded-json.tim}",
      containerFactory = "ffmlibKafkaListenerContainerFactory", autoStartup = "false")
  public void tim(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
    consume(SupportedMessageType.TIM, "RawEncodedTIMJsonRouter", record, acknowledgment);
  }

  @KafkaListener(id = "RawEncodedSRMJsonRouter", groupId = "RawEncodedSRMJsonRouter",
      topics = "${ode.kafka.topics.raw-encoded-json.srm}",
      containerFactory = "ffmlibKafkaListenerContainerFactory", autoStartup = "false")
  public void srm(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
    consume(SupportedMessageType.SRM, "RawEncodedSRMJsonRouter", record, acknowledgment);
  }

  @KafkaListener(id = "RawEncodedSSMJsonRouter", groupId = "RawEncodedSSMJsonRouter",
      topics = "${ode.kafka.topics.raw-encoded-json.ssm}",
      containerFactory = "ffmlibKafkaListenerContainerFactory", autoStartup = "false")
  public void ssm(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
    consume(SupportedMessageType.SSM, "RawEncodedSSMJsonRouter", record, acknowledgment);
  }

  @KafkaListener(id = "RawEncodedPSMJsonRouter", groupId = "RawEncodedPSMJsonRouter",
      topics = "${ode.kafka.topics.raw-encoded-json.psm}",
      containerFactory = "ffmlibKafkaListenerContainerFactory", autoStartup = "false")
  public void psm(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
    consume(SupportedMessageType.PSM, "RawEncodedPSMJsonRouter", record, acknowledgment);
  }

  @KafkaListener(id = "RawEncodedSDSMJsonRouter", groupId = "RawEncodedSDSMJsonRouter",
      topics = "${ode.kafka.topics.raw-encoded-json.sdsm}",
      containerFactory = "ffmlibKafkaListenerContainerFactory", autoStartup = "false")
  public void sdsm(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
    consume(SupportedMessageType.SDSM, "RawEncodedSDSMJsonRouter", record, acknowledgment);
  }

  @KafkaListener(id = "RawEncodedRTCMJsonRouter", groupId = "RawEncodedRTCMJsonRouter",
      topics = "${ode.kafka.topics.raw-encoded-json.rtcm}",
      containerFactory = "ffmlibKafkaListenerContainerFactory", autoStartup = "false")
  public void rtcm(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
    consume(SupportedMessageType.RTCM, "RawEncodedRTCMJsonRouter", record, acknowledgment);
  }

  @KafkaListener(id = "RawEncodedRSMJsonRouter", groupId = "RawEncodedRSMJsonRouter",
      topics = "${ode.kafka.topics.raw-encoded-json.rsm}",
      containerFactory = "ffmlibKafkaListenerContainerFactory", autoStartup = "false")
  public void rsm(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
    consume(SupportedMessageType.RSM, "RawEncodedRSMJsonRouter", record, acknowledgment);
  }

  @Override
  public Health health() {
    Map<String, String> allUnhealthy = new HashMap<>(unhealthyListeners);
    allUnhealthy.putAll(stoppedListeners);
    if (!startupComplete) {
      return Health.down().withDetail("ffmStartup", "listeners_not_ready")
          .withDetail("ffmListeners", Map.copyOf(allUnhealthy)).build();
    }
    if (allUnhealthy.isEmpty()) {
      return Health.up().build();
    }
    return Health.down().withDetail("ffmListeners", Map.copyOf(allUnhealthy)).build();
  }

  /** Marks the service ready after every configured raw consumer has joined its group. */
  void markStartupComplete() {
    startupComplete = true;
  }

  /** Records startup failure while keeping the service not ready. */
  void markStartupFailure(Throwable error) {
    startupComplete = false;
    unhealthyListeners.put("startup", error.getClass().getSimpleName());
  }

  /** Marks a raw listener unhealthy after Kafka reports a non-transient offset commit failure. */
  void recordCommitFailure(String listenerId, Exception error) {
    String reason = "offset_commit_" + error.getClass().getSimpleName();
    unhealthyListeners.put(listenerId, reason);
    log.error("Offset commit failed for FFM listener {}; confirmed output may replay", listenerId,
        error);
  }

  /** Records that a listener container is stopping so sibling threads cannot clear DOWN health. */
  void markListenerStopped(String listenerId, String reason) {
    unhealthyListeners.put(listenerId, reason);
    stoppedListeners.put(listenerId, reason);
  }

  /** Clears per-partition pending send and failure state when partitions are revoked or lost. */
  void clearPartitionState(Collection<TopicPartition> partitions) {
    if (partitions == null) {
      return;
    }
    for (TopicPartition partition : partitions) {
      pendingOutputs.remove(partition);
      pendingQuarantines.remove(partition);
      consecutiveInfrastructureFailures.remove(partition);
    }
  }

  private void consume(SupportedMessageType type, String listenerId,
      ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
    PreparedDecodedMessage prepared;
    long listenerEntry = System.currentTimeMillis();
    if (record.timestamp() > 0) {
      rawAgeTimer.record(Math.max(0, listenerEntry - record.timestamp()), TimeUnit.MILLISECONDS);
    }
    long parseStart = System.nanoTime();
    RawEncodedJsonService.FfmDecodeInput raw;
    try {
      raw = rawService.parseFfmDecodeInput(record.value(), type);
    } catch (Exception error) {
      parseTimer.record(System.nanoTime() - parseStart, TimeUnit.NANOSECONDS);
      rejectRecord(type, listenerId, record, acknowledgment, error, false);
      return;
    }
    parseTimer.record(System.nanoTime() - parseStart, TimeUnit.NANOSECONDS);

    try {
      prepared = decoder.prepareRaw(raw.metadata(), raw.uperBytes(), record.key(), type);
    } catch (Exception error) {
      rejectRecord(type, listenerId, record, acknowledgment, error, true);
      return;
    }

    TopicPartition partition = new TopicPartition(record.topic(), record.partition());
    PublicationOutcome outcome;
    try {
      outcome = publishWithRetry(record, prepared);
    } catch (RejectedOutput rejected) {
      // Kafka rejects this decoded record itself, so every redelivery would fail the same way.
      log.error("Kafka rejected the decoded output for {} offset {}; quarantining the raw record",
          record.topic(), record.offset(), rejected.getCause());
      quarantine(record, listenerId, rawTopic(type), FfmlibFailures.OUTPUT_REJECTED, 1);
      resetInfrastructureFailures(partition);
      acknowledge(listenerId, acknowledgment);
      unhealthyListeners.remove(listenerId);
      return;
    } catch (RuntimeException error) {
      unhealthyListeners.put(listenerId, error.getClass().getSimpleName());
      throw error;
    }
    resetInfrastructureFailures(partition);
    if (outcome == PublicationOutcome.SKIPPED_DISABLED) {
      acknowledge(listenerId, acknowledgment);
      unhealthyListeners.remove(listenerId);
      return;
    }
    decoder.recordRawConfirmed(prepared);
    acknowledge(listenerId, acknowledgment);
    // A confirmed and committed record shows the listener has recovered from earlier failures.
    unhealthyListeners.remove(listenerId);
  }

  /**
   * Quarantines a record that could not be parsed or decoded. Operational failures are counted:
   * once enough consecutive records fail that way and the codec also fails to decode a known-valid
   * reference message, the fault is treated as systemic, so the listener stops and leaves the
   * record uncommitted instead of quarantining it.
   */
  private void rejectRecord(SupportedMessageType type, String listenerId,
      ConsumerRecord<String, String> record, Acknowledgment acknowledgment, Exception error,
      boolean decodedMapping) {
    TopicPartition partition = new TopicPartition(record.topic(), record.partition());
    FfmlibDecodeService.InfrastructureFailure failure =
        FfmlibFailures.findInfrastructureFailure(error);
    if (failure == null) {
      quarantine(record, listenerId, rawTopic(type), FfmlibFailures.category(error,
          decodedMapping), 1);
      resetInfrastructureFailures(partition);
      acknowledge(listenerId, acknowledgment);
      // A confirmed quarantine shows that earlier publication failures have cleared.
      unhealthyListeners.remove(listenerId);
      return;
    }

    AtomicInteger failures = consecutiveInfrastructureFailures
        .computeIfAbsent(partition, key -> new AtomicInteger());
    // The count is stored only after the record is quarantined, so a record redelivered after a
    // failed quarantine publication is not counted twice.
    int consecutive = failures.get() + 1;
    if (consecutive >= infrastructureHaltThreshold) {
      if (!decoder.codecDecodesReferenceMessage()) {
        String reason = "infrastructure_" + failure.getClass().getSimpleName();
        unhealthyListeners.put(listenerId, reason);
        stoppedListeners.put(listenerId, reason);
        log.error("FFM native decode failed operationally for {} consecutive records on listener"
            + " {} and the codec cannot decode a reference message; stopping it and leaving {}"
            + " offset {} uncommitted", consecutive, listenerId, record.topic(), record.offset(),
            failure);
        throw failure;
      }
      // The codec still works, so the failures come from the inputs themselves (for example a
      // native error the classifier does not recognize). Halting would let input stop the type.
      log.error("FFM native decode failed operationally for {} consecutive records on listener {},"
          + " but the codec decodes a reference message; quarantining {} offset {} and"
          + " continuing", consecutive, listenerId, record.topic(), record.offset(), failure);
      consecutive = 0;
    } else {
      log.error("FFM native decode failed operationally for {} offset {}; quarantining it"
          + " ({} of {} consecutive failures before the codec is checked)", record.topic(),
          record.offset(), consecutive, infrastructureHaltThreshold, failure);
    }
    quarantine(record, listenerId, rawTopic(type), FfmlibFailures.INFRASTRUCTURE, 1);
    failures.set(consecutive);
    infrastructureQuarantines.computeIfAbsent(type, key -> meters.counter(
        "ode.ffmlib.infrastructure.quarantined", "type", key.name())).increment();
    acknowledge(listenerId, acknowledgment);
    unhealthyListeners.remove(listenerId);
  }

  private void resetInfrastructureFailures(TopicPartition partition) {
    AtomicInteger failures = consecutiveInfrastructureFailures.get(partition);
    if (failures != null) {
      failures.set(0);
    }
  }

  private void acknowledge(String listenerId, Acknowledgment acknowledgment) {
    commitTracker.beginCommit();
    try {
      acknowledgment.acknowledge();
      commitTracker.completeSynchronousCommit();
    } catch (RuntimeException error) {
      commitTracker.cancelCommit();
      if (FfmlibFailures.isTransientCommitFailure(error)) {
        // Synchronous commits follow the asynchronous commit callback: a later commit covers
        // this offset, or the record is redelivered after the rebalance (at-least-once).
        log.warn("Offset commit for FFM listener {} did not complete ({}); a later commit or"
            + " redelivery covers it", listenerId, error.getClass().getSimpleName());
        return;
      }
      recordCommitFailure(listenerId, error);
      throw error;
    }
  }

  private PublicationOutcome publishWithRetry(ConsumerRecord<String, String> record,
      PreparedDecodedMessage message) {
    TopicPartition partition = new TopicPartition(record.topic(), record.partition());
    long deadline = System.nanoTime() + publishConfirmationBudgetNanos;
    for (int attempt = 1; attempt <= MAX_PUBLISH_ATTEMPTS; attempt++) {
      long remaining = deadline - System.nanoTime();
      if (remaining <= 0) {
        throw failedPublication(message, new TimeoutException(
            "FFM output was not confirmed within the 30-second overall budget"));
      }
      CompletableFuture<PublicationOutcome> confirmation = attempt == 1
          ? takePending(pendingOutputs, partition, record.offset())
          : null;
      if (confirmation == null) {
        confirmation = output.publish(message);
      }
      try {
        remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
          throw new TimeoutException(
              "FFM output was not confirmed within the 30-second overall budget");
        }
        return confirmation.get(remaining, TimeUnit.NANOSECONDS);
      } catch (InterruptedException error) {
        Thread.currentThread().interrupt();
        decoder.recordRawPublishFailure(message);
        throw new IllegalStateException("FFM output confirmation interrupted", error);
      } catch (TimeoutException error) {
        // The Kafka send may still complete. Do not overlap it with another application send,
        // either now or when this record is redelivered.
        pendingOutputs.put(partition, new PendingSend<>(record.offset(), confirmation));
        throw failedPublication(message, error);
      } catch (ExecutionException error) {
        if (FfmlibFailures.isRecordRejection(error.getCause())) {
          decoder.recordRawPublishFailure(message);
          throw new RejectedOutput(error.getCause());
        }
        if (attempt == MAX_PUBLISH_ATTEMPTS || System.nanoTime() >= deadline) {
          throw failedPublication(message, error);
        }
        try {
          long delayNanos = Math.min(TimeUnit.MILLISECONDS.toNanos(RETRY_DELAY_MILLIS),
              Math.max(0, deadline - System.nanoTime()));
          if (delayNanos > 0) {
            TimeUnit.NANOSECONDS.sleep(delayNanos);
          }
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          decoder.recordRawPublishFailure(message);
          throw new IllegalStateException("FFM publication retry interrupted", interrupted);
        }
      }
    }
    throw new IllegalStateException("FFM publication attempts ended unexpectedly");
  }

  private RuntimeException failedPublication(PreparedDecodedMessage message, Throwable error) {
    decoder.recordRawPublishFailure(message);
    return new FfmlibPublicationFailure("FFM output publication failed after retries", error);
  }

  private void quarantine(ConsumerRecord<String, String> original, String listenerId,
      String sourceTopic, String category, int attempts) {
    String dltTopic = FfmlibDeadLetterTopics.forRawTopic(sourceTopic);
    if (output.skipIfDisabled(dltTopic)) {
      // Startup does not require a disabled topic to exist, so sending would fail on every
      // redelivery. The record is dropped by configuration and the caller commits its offset.
      log.debug("Dead-letter topic {} is disabled; not quarantining {} offset {} ({})", dltTopic,
          original.topic(), original.offset(), category);
      return;
    }
    ProducerRecord<String, String> deadLetter = new ProducerRecord<>(dltTopic, original.key(),
        original.value());
    deadLetter.headers()
        .add("source-topic", bytes(original.topic()))
        .add("source-partition", bytes(Integer.toString(original.partition())))
        .add("source-offset", bytes(Long.toString(original.offset())))
        .add("source-timestamp", bytes(Long.toString(original.timestamp())))
        .add("failure-category", bytes(category))
        .add("attempt-count", bytes(Integer.toString(attempts)));
    TopicPartition partition = new TopicPartition(original.topic(), original.partition());
    CompletableFuture<SendResult<String, String>> confirmation = null;
    try {
      confirmation = takePending(pendingQuarantines, partition, original.offset());
      if (confirmation == null) {
        confirmation = quarantineProducer.send(deadLetter);
      }
      confirmation.get(quarantineTimeoutNanos, TimeUnit.NANOSECONDS);
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      unhealthyListeners.put(listenerId, error.getClass().getSimpleName());
      log.error("Interrupted publishing FFM quarantine record to {}; leaving {} offset {} "
          + "uncommitted", dltTopic, original.topic(), original.offset(), error);
      throw new IllegalStateException("FFM quarantine publication interrupted", error);
    } catch (Exception error) {
      if (FfmlibFailures.isRecordRejection(error)) {
        // Kafka rejects the dead-letter record itself (for example, adding headers pushed it over
        // max.request.size). Retrying it forever would wedge the partition, so drop it and commit.
        rejectedQuarantines.computeIfAbsent(dltTopic, topic -> meters.counter(
            "ode.ffmlib.quarantine.rejected", "topic", topic)).increment();
        log.error("Kafka rejected the FFM quarantine record for {} ({} offset {}); dropping it"
            + " and committing the offset", dltTopic, original.topic(), original.offset(), error);
        return;
      }
      if (error instanceof TimeoutException) {
        // As with decoded output, a redelivery waits for this send instead of sending again.
        pendingQuarantines.put(partition, new PendingSend<>(original.offset(), confirmation));
      }
      unhealthyListeners.put(listenerId, FfmlibPublicationFailure.class.getSimpleName());
      log.error("Unable to publish FFM quarantine record to {}; leaving {} offset {} uncommitted",
          dltTopic, original.topic(), original.offset(), error);
      throw new FfmlibPublicationFailure("FFM quarantine publication failed", error);
    }
  }

  private String rawTopic(SupportedMessageType type) {
    return switch (type) {
      case BSM -> topics.getBsm();
      case SPAT -> topics.getSpat();
      case MAP -> topics.getMap();
      case TIM -> topics.getTim();
      case SRM -> topics.getSrm();
      case SSM -> topics.getSsm();
      case PSM -> topics.getPsm();
      case SDSM -> topics.getSdsm();
      case RTCM -> topics.getRtcm();
      case RSM -> topics.getRsm();
    };
  }

  private static byte[] bytes(String value) {
    return value.getBytes(StandardCharsets.UTF_8);
  }

  /**
   * Removes the partition's pending send and returns it when it belongs to this offset. A pending
   * send for another offset is stale (its record was committed elsewhere) and is dropped.
   */
  private static <T> CompletableFuture<T> takePending(Map<TopicPartition, PendingSend<T>> pending,
      TopicPartition partition, long offset) {
    PendingSend<T> send = pending.remove(partition);
    return send != null && send.offset() == offset ? send.confirmation() : null;
  }

  /** A send that was unresolved when its record's confirmation wait ended. */
  private record PendingSend<T>(long offset, CompletableFuture<T> confirmation) {
  }

  /** Kafka rejected the decoded record itself, so retrying it cannot succeed. */
  private static final class RejectedOutput extends RuntimeException {
    private RejectedOutput(Throwable cause) {
      super(cause);
    }
  }
}
