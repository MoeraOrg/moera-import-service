package org.moera.importer.application;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.moera.importer.config.CreateRateProperties;
import org.moera.importer.model.BodyFormat;
import org.moera.importer.model.Destination;
import org.moera.importer.model.Message;
import org.moera.importer.moera.CreatedPosting;
import org.moera.importer.moera.DestinationCapabilities;
import org.moera.importer.moera.MoeraOutcomeUnknownException;
import org.moera.importer.moera.MoeraPermanentException;
import org.moera.importer.moera.MoeraService;
import org.moera.importer.observability.ImportMetrics;
import org.moera.importer.persistence.PublicationClaim;
import org.moera.importer.persistence.MessageLinkPreview;
import org.moera.importer.persistence.PublicationContext;
import org.moera.importer.persistence.PublicationDestinationState;
import org.moera.importer.persistence.PublicationRepository;
import org.moera.importer.persistence.PublicationSnapshotChangedException;
import org.moera.importer.persistence.DestinationCreateSlot;
import org.moera.importer.persistence.DestinationRepository;
import org.moera.lib.node.types.SourceFormat;
import org.moera.lib.node.types.PostingInfo;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;

class PublicationProcessorTest {

    private static final Instant NOW = Instant.parse("2026-08-28T00:00:00Z");

    private PublicationProcessor publicationProcessor;
    private RecordingPublicationRepository publicationRepository;
    private RecordingDestinationRepository destinationRepository;
    private FakeMoeraService moeraService;
    private SimpleMeterRegistry meterRegistry;

    @BeforeEach
    void configureProcessor() {
        publicationProcessor = new PublicationProcessor();
        publicationRepository = new RecordingPublicationRepository();
        destinationRepository = new RecordingDestinationRepository();
        moeraService = new FakeMoeraService();
        meterRegistry = new SimpleMeterRegistry();
        ImportMetrics importMetrics = new ImportMetrics();
        ReflectionTestUtils.setField(importMetrics, "meterRegistry", meterRegistry);
        ReflectionTestUtils.setField(publicationProcessor, "clock", Clock.fixed(NOW, ZoneOffset.UTC));
        ReflectionTestUtils.setField(publicationProcessor, "moeraService", moeraService);
        ReflectionTestUtils.setField(publicationProcessor, "importMetrics", importMetrics);
        ReflectionTestUtils.setField(
            publicationProcessor, "createRateProperties", new CreateRateProperties()
        );
        ReflectionTestUtils.setField(
            publicationProcessor, "destinationRepository", destinationRepository
        );
        PublicationPayloadBuilder builder = new PublicationPayloadBuilder();
        PublicationLinkRewriter rewriter = new PublicationLinkRewriter();
        ReflectionTestUtils.setField(rewriter, "moeraService", moeraService);
        ReflectionTestUtils.setField(publicationProcessor, "publicationLinkRewriter", rewriter);
        ReflectionTestUtils.setField(publicationProcessor, "publicationPayloadBuilder", builder);
        ReflectionTestUtils.setField(
            publicationProcessor, "publicationRepository", publicationRepository
        );
        ReflectionTestUtils.setField(
            publicationProcessor,
            "retryPolicy",
            new RetryPolicy(Duration.ofMinutes(1), Duration.ofHours(1), 0, () -> 0.5)
        );
    }

    @Test
    void createsNonEmptyPublicationAndPersistsPostingStoriesAndPin() {
        publicationRepository.context = context(null, destinationState(null, Map.of()), "Body", true, false);
        moeraService.createdPosting = new CreatedPosting(
            "posting-1", NOW, linkedMap("timeline", "story-1", "news", "story-2")
        );

        publicationProcessor.process(claim());

        assertThat(moeraService.operations).containsExactly("capabilities", "create");
        assertThat(publicationRepository.completion).isEqualTo("created");
        assertThat(publicationRepository.postingId).isEqualTo("posting-1");
        assertThat(publicationRepository.destinationState.pinned()).isTrue();
        assertThat(publicationRepository.destinationState.storyIds())
            .containsEntry("timeline", "story-1")
            .containsEntry("news", "story-2");
        assertThat(destinationRepository.acquisitions).isEqualTo(1);
        assertThat(destinationRepository.destinationId).isEqualTo(7);
        assertThat(destinationRepository.interval).isEqualTo(Duration.ofSeconds(6));
    }

    @Test
    void defersFirstCreateWhenDestinationSlotIsNotDue() {
        publicationRepository.context = context(null, destinationState(null, Map.of()), "Body", false, false,
            new MessageLinkPreview(11, 0, null, "https://moera.page/@alice/~/post/123", null, null, null, null));
        destinationRepository.slot = new DestinationCreateSlot.Deferred(NOW.plusSeconds(6));
        destinationRepository.deferredUntil = NOW.plusSeconds(6);

        publicationProcessor.process(claim());

        assertThat(moeraService.operations).containsExactly("capabilities");
        assertThat(publicationRepository.deferredUntil).isEqualTo(NOW.plusSeconds(6));
        assertThat(publicationRepository.error).isNull();
        assertThat(meterRegistry.get("publication_rate_limited_total").counter().count()).isEqualTo(1);
        assertThat(meterRegistry.find("publication_failures_total").counter()).isNull();
    }

    @Test
    void checksSlotAgainAfterFetchingPostingPreview() {
        publicationRepository.context = context(null, destinationState(null, Map.of()), "Body", false, false,
            new MessageLinkPreview(11, 0, null, "https://moera.page/@alice/~/post/123", null, null, null, null));
        destinationRepository.slot = new DestinationCreateSlot.Deferred(NOW.plusSeconds(6));

        publicationProcessor.process(claim());

        assertThat(moeraService.operations).containsExactly("capabilities", "getPosting");
        assertThat(publicationRepository.deferredUntil).isEqualTo(NOW.plusSeconds(6));
    }

    @Test
    void reportsStaleClaimWhenRateDeferralRejectsToken() {
        publicationRepository.context = context(null, destinationState(null, Map.of()), "Body", false, false);
        publicationRepository.deferAccepted = false;
        destinationRepository.slot = new DestinationCreateSlot.Deferred(NOW.plusSeconds(6));
        Logger logger = (Logger) LoggerFactory.getLogger(PublicationProcessor.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        try {
            publicationProcessor.process(claim());
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }

        assertThat(moeraService.operations).containsExactly("capabilities");
        assertThat(meterRegistry.find("publication_rate_limited_total").counter()).isNull();
        assertThat(appender.list).anySatisfy(event -> assertThat(event.getFormattedMessage())
            .contains(
                "operation=publication_delivery",
                "publication_id=17",
                "attempt=3",
                "target_revision=5",
                "result=stale_claim"
            ));
    }

    @Test
    void updatesExistingNonEmptyPublicationWithoutChangingFeedMembership() {
        publicationRepository.context = context(
            "posting-1", destinationState(false, linkedMap("timeline", "story-1")), "Updated", false, false
        );

        publicationProcessor.process(claim());

        assertThat(moeraService.operations).containsExactly("capabilities", "update:posting-1");
        assertThat(moeraService.lastPayload.publications()).isNotEmpty();
        assertThat(publicationRepository.completion).isEqualTo("updated");
        assertThat(publicationRepository.destinationState.storyIds()).containsEntry("timeline", "story-1");
        assertThat(destinationRepository.acquisitions).isZero();
    }

    @Test
    void deletesExistingPostWhenAllContentDisappears() {
        publicationRepository.context = context(
            "posting-1", destinationState(true, linkedMap("timeline", "story-1")), "", false, true
        );

        publicationProcessor.process(claim());

        assertThat(moeraService.operations).containsExactly("capabilities", "delete:posting-1");
        assertThat(publicationRepository.completion).isEqualTo("deleted");
        assertThat(publicationRepository.destinationState)
            .isEqualTo(new PublicationDestinationState(null, Map.of()));
        assertThat(destinationRepository.acquisitions).isZero();
    }

    @Test
    void completesEmptyNeverCreatedPublicationWithoutExternalMutation() {
        publicationRepository.context = context(null, destinationState(null, Map.of()), "", false, true);

        publicationProcessor.process(claim());

        assertThat(moeraService.operations).containsExactly("capabilities");
        assertThat(publicationRepository.completion).isEqualTo("deleted");
        assertThat(publicationRepository.destinationState)
            .isEqualTo(new PublicationDestinationState(null, Map.of()));
        assertThat(destinationRepository.acquisitions).isZero();
    }

    @Test
    void retriesUnknownCreateOutcomeWithoutCompletingRevision() {
        publicationRepository.context = context(null, destinationState(null, Map.of()), "Body", false, false);
        moeraService.createFailure = new MoeraOutcomeUnknownException("create outcome unknown", null);

        publicationProcessor.process(claim());

        assertThat(publicationRepository.completion).isNull();
        assertThat(publicationRepository.nextAttemptAt).isEqualTo(NOW.plus(Duration.ofMinutes(4)));
        assertThat(publicationRepository.error).isEqualTo("create outcome unknown");
        assertThat(meterRegistry.get("publication_unknown_outcomes_total").counter().count()).isEqualTo(1);
        assertThat(destinationRepository.acquisitions).isEqualTo(1);
    }

    @Test
    void stopsSchedulingAfterSameRetryableFailureTypeForOneDay() {
        publicationRepository.context = context(null, destinationState(null, Map.of()), "Body", false, false);
        var cause = new IllegalStateException("connection reset");
        moeraService.createFailure = new MoeraOutcomeUnknownException("create outcome unknown", cause);
        PublicationClaim claim = new PublicationClaim(
            17,
            5,
            UUID.randomUUID(),
            3,
            new FailureSeries(cause.getClass().getName(), NOW.minus(Duration.ofDays(1)))
        );

        publicationProcessor.process(claim);

        assertThat(publicationRepository.failed).isTrue();
        assertThat(publicationRepository.nextAttemptAt).isNull();
        assertThat(meterRegistry.get("publication_failures_total")
            .tag("result", "permanent").counter().count()).isEqualTo(1);
    }

    @Test
    void reportsStaleClaimWhenRetryableFailureCompletionRejectsToken() {
        publicationRepository.context = context(null, destinationState(null, Map.of()), "Body", false, false);
        publicationRepository.failureAccepted = false;
        moeraService.createFailure = new MoeraOutcomeUnknownException("create outcome unknown", null);
        Logger logger = (Logger) LoggerFactory.getLogger(PublicationProcessor.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        try {
            publicationProcessor.process(claim());
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }

        assertThat(meterRegistry.find("publication_unknown_outcomes_total").counter()).isNull();
        assertThat(meterRegistry.find("publication_failures_total").counter()).isNull();
        assertThat(appender.list).anySatisfy(event -> assertThat(event.getFormattedMessage())
            .contains("result=stale_claim"));
    }

    @Test
    void pinsEveryStoredStoryAfterUpdatingPost() {
        publicationRepository.context = context(
            "posting-1",
            destinationState(false, linkedMap("timeline", "story-1", "news", "story-2")),
            "Body",
            true,
            false
        );

        publicationProcessor.process(claim());

        assertThat(moeraService.operations).containsExactly(
            "capabilities", "update:posting-1", "story:story-1:true", "story:story-2:true"
        );
        assertThat(publicationRepository.completion).isEqualTo("updated");
        assertThat(publicationRepository.destinationState.pinned()).isTrue();
    }

    @Test
    void unpinsEveryStoredStory() {
        publicationRepository.context = context(
            "posting-1",
            destinationState(true, linkedMap("timeline", "story-1", "news", "story-2")),
            "Body",
            false,
            false
        );

        publicationProcessor.process(claim());

        assertThat(moeraService.operations).containsExactly(
            "capabilities", "update:posting-1", "story:story-1:false", "story:story-2:false"
        );
        assertThat(publicationRepository.destinationState.pinned()).isFalse();
    }

    @Test
    void partialStoryUpdateFailureRetriesWithoutCompletingRevision() {
        publicationRepository.context = context(
            "posting-1",
            destinationState(false, linkedMap("timeline", "story-1", "news", "story-2")),
            "Body",
            true,
            false
        );
        moeraService.failingStoryId = "story-2";
        moeraService.storyFailure = new MoeraOutcomeUnknownException("story outcome unknown", null);

        publicationProcessor.process(claim());

        assertThat(moeraService.operations).containsExactly(
            "capabilities", "update:posting-1", "story:story-1:true", "story:story-2:true"
        );
        assertThat(publicationRepository.completion).isNull();
        assertThat(publicationRepository.nextAttemptAt).isEqualTo(NOW.plus(Duration.ofMinutes(4)));
        assertThat(publicationRepository.error).isEqualTo("story outcome unknown");
    }

    @Test
    void preservesStoryOrderAcrossImmutableDeliveryBoundaries() {
        Map<String, String> stories = linkedMap(
            "feed-0", "story-0",
            "feed-1", "story-1",
            "feed-2", "story-2",
            "feed-3", "story-3",
            "feed-4", "story-4",
            "feed-5", "story-5",
            "feed-6", "story-6",
            "feed-7", "story-7",
            "feed-8", "story-8",
            "feed-9", "story-9",
            "feed-10", "story-10",
            "feed-11", "story-11"
        );
        List<String> expectedOrder = List.copyOf(stories.keySet());
        PublicationDestinationState destinationState = destinationState(false, stories);

        assertThat(destinationState.storyIds().keySet()).containsExactlyElementsOf(expectedOrder);
        assertThat(context("posting-1", destinationState, "Body", false, false)
            .destinationStoryIds().keySet()).containsExactlyElementsOf(expectedOrder);
        assertThat(new CreatedPosting("posting-1", NOW, stories).storyIds().keySet())
            .containsExactlyElementsOf(expectedOrder);
    }

    @Test
    void permanentFailureStopsAutomaticScheduling() {
        publicationRepository.context = context(
            "posting-1", destinationState(null, Map.of()), "Body", false, false
        );
        moeraService.updateFailure = new MoeraPermanentException("invalid posting", null);

        publicationProcessor.process(claim());

        assertThat(publicationRepository.completion).isNull();
        assertThat(publicationRepository.failed).isTrue();
        assertThat(publicationRepository.error).isEqualTo("invalid posting");
    }

    @Test
    void releasesClaimImmediatelyWhenRevisionChangedBeforeSnapshot() {
        publicationRepository.snapshotChanged = true;

        publicationProcessor.process(claim());

        assertThat(moeraService.operations).isEmpty();
        assertThat(publicationRepository.completion).isNull();
        assertThat(publicationRepository.nextAttemptAt).isEqualTo(NOW);
        assertThat(publicationRepository.error).isNull();
    }

    private PublicationClaim claim() {
        return new PublicationClaim(17, 5, UUID.randomUUID(), 3);
    }

    private PublicationContext context(
        String destinationPostId,
        PublicationDestinationState destinationState,
        String body,
        boolean pinned,
        boolean deleted,
        MessageLinkPreview... previews
    ) {
        ObjectNode empty = objectNode();
        Destination destination = new Destination(7, "destination.example", NOW, NOW);
        Message message = new Message(
            11,
            5,
            "message-1",
            0,
            deleted,
            pinned,
            NOW.minusSeconds(60),
            body,
            BodyFormat.HTML,
            hash(1),
            empty,
            NOW,
            NOW
        );
        return new PublicationContext(
            17,
            5,
            destination,
            List.of("timeline", "news"),
            destinationPostId,
            destinationState.pinned(),
            destinationState.storyIds(),
            List.of(new PublicationContext.Member(message, List.of(previews))),
            List.of()
        );
    }

    private PublicationDestinationState destinationState(Boolean pinned, Map<String, String> storyIds) {
        return new PublicationDestinationState(pinned, storyIds);
    }

    private Map<String, String> linkedMap(String... keysAndValues) {
        Map<String, String> result = new LinkedHashMap<>();
        for (int index = 0; index < keysAndValues.length; index += 2) {
            result.put(keysAndValues[index], keysAndValues[index + 1]);
        }
        return result;
    }

    private ObjectNode objectNode() {
        return JsonNodeFactory.instance.objectNode();
    }

    private byte[] hash(int firstByte) {
        byte[] hash = new byte[32];
        hash[0] = (byte) firstByte;
        return hash;
    }

    private static class RecordingPublicationRepository extends PublicationRepository {

        private PublicationContext context;
        private String completion;
        private String postingId;
        private PublicationDestinationState destinationState;
        private Instant nextAttemptAt;
        private Instant deferredUntil;
        private String error;
        private boolean failed;
        private boolean snapshotChanged;
        private boolean deferAccepted = true;
        private boolean failureAccepted = true;

        @Override
        public PublicationContext loadContext(long publicationId, int targetRevision) {
            if (snapshotChanged) {
                throw new PublicationSnapshotChangedException();
            }
            return context;
        }

        @Override
        public Optional<UUID> prepareCreate(PublicationClaim claim) {
            return Optional.of(UUID.randomUUID());
        }

        @Override
        public boolean created(PublicationContext sent, UUID token, CreatedPosting created, boolean pinned) {
            completion = "created";
            postingId = created.postingId();
            destinationState = new PublicationDestinationState(pinned, created.storyIds());
            return true;
        }

        @Override
        public boolean updated(
            long publicationId,
            UUID token,
            int targetRevision,
            PublicationDestinationState destinationState
        ) {
            completion = "updated";
            this.destinationState = destinationState;
            return true;
        }

        @Override
        public boolean deleted(
            long publicationId,
            UUID token,
            int targetRevision,
            PublicationDestinationState destinationState
        ) {
            completion = "deleted";
            this.destinationState = destinationState;
            return true;
        }

        @Override
        public boolean retry(
            long publicationId,
            UUID token,
            int targetRevision,
            Instant nextAttemptAt,
            String error,
            FailureSeries failureSeries
        ) {
            this.nextAttemptAt = nextAttemptAt;
            this.error = error;
            return failureAccepted;
        }

        @Override
        public boolean deferCreateRate(long publicationId, UUID token, Instant nextAttemptAt) {
            deferredUntil = nextAttemptAt;
            return deferAccepted;
        }

        @Override
        public boolean fail(
            long publicationId,
            UUID token,
            int targetRevision,
            String error,
            FailureSeries failureSeries
        ) {
            failed = true;
            this.error = error;
            return failureAccepted;
        }

    }

    private static class RecordingDestinationRepository extends DestinationRepository {

        private DestinationCreateSlot slot = new DestinationCreateSlot.Acquired();
        private int acquisitions;
        private long destinationId;
        private Duration interval;
        private Instant deferredUntil;

        @Override
        public Optional<Instant> deferredCreateUntil(long destinationId) {
            return Optional.ofNullable(deferredUntil);
        }

        @Override
        public DestinationCreateSlot acquireCreateSlot(long destinationId, Duration interval) {
            acquisitions++;
            this.destinationId = destinationId;
            this.interval = interval;
            return slot;
        }

    }

    private static class FakeMoeraService extends MoeraService {

        private final List<String> operations = new ArrayList<>();

        private DestinationCapabilities capabilities = new DestinationCapabilities(
            1000, List.of(SourceFormat.HTML)
        );
        private CreatedPosting createdPosting = new CreatedPosting("posting-1", NOW, Map.of());
        private RuntimeException createFailure;
        private RuntimeException updateFailure;
        private RuntimeException storyFailure;
        private String failingStoryId;
        private PublicationPayload lastPayload;

        @Override
        public PostingInfo getPosting(String nodeName, String postingId) {
            operations.add("getPosting");
            return new PostingInfo();
        }

        @Override
        public DestinationCapabilities capabilities(Destination destination) {
            operations.add("capabilities");
            return capabilities;
        }

        @Override
        public CreatedPosting createPost(Destination destination, PublicationPayload payload, UUID idempotencyKey) {
            operations.add("create");
            lastPayload = payload;
            throwIfPresent(createFailure);
            return createdPosting;
        }

        @Override
        public void updatePost(Destination destination, String postingId, PublicationPayload payload) {
            operations.add("update:" + postingId);
            lastPayload = payload;
            throwIfPresent(updateFailure);
        }

        @Override
        public void deletePost(Destination destination, String postingId) {
            operations.add("delete:" + postingId);
        }

        @Override
        public void updateStory(Destination destination, String storyId, boolean pinned) {
            operations.add("story:" + storyId + ":" + pinned);
            if (storyId.equals(failingStoryId)) {
                throwIfPresent(storyFailure);
            }
        }

        private void throwIfPresent(RuntimeException failure) {
            if (failure != null) {
                throw failure;
            }
        }

    }

}
