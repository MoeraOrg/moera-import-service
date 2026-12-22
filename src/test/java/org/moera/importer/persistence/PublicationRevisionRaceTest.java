package org.moera.importer.persistence;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import jakarta.inject.Inject;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.moera.importer.application.FailureSeries;
import org.moera.importer.application.PublicationProcessor;
import org.moera.importer.model.BodyFormat;
import org.moera.importer.model.Message;
import org.moera.importer.moera.CreatedPosting;
import org.moera.importer.moera.MoeraClientFactory;
import org.moera.importer.source.SourceLinkPreview;
import org.moera.importer.source.SourceMedia;
import org.moera.importer.source.SourceMessage;
import org.moera.lib.http.Header;
import org.moera.lib.http.Response;
import org.moera.lib.node.MoeraNode;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.moera.importer.persistence.jooq.enums.AccessState.GRANTED;
import static org.moera.importer.persistence.jooq.enums.PublicationMediaStatus.PENDING;
import static org.moera.importer.persistence.jooq.enums.PublicationMediaStatus.UPLOADED;
import static org.moera.importer.persistence.jooq.enums.SourceType.TELEGRAM;
import static org.moera.importer.persistence.jooq.enums.SubscriptionState.ACTIVE;
import static org.moera.importer.persistence.jooq.tables.Channels.CHANNELS;
import static org.moera.importer.persistence.jooq.tables.Destinations.DESTINATIONS;
import static org.moera.importer.persistence.jooq.tables.Media.MEDIA;
import static org.moera.importer.persistence.jooq.tables.Messages.MESSAGES;
import static org.moera.importer.persistence.jooq.tables.Mirrors.MIRRORS;
import static org.moera.importer.persistence.jooq.tables.PublicationMedia.PUBLICATION_MEDIA;
import static org.moera.importer.persistence.jooq.tables.PublicationMessages.PUBLICATION_MESSAGES;
import static org.moera.importer.persistence.jooq.tables.Publications.PUBLICATIONS;
import static org.moera.importer.persistence.jooq.tables.PublicationStories.PUBLICATION_STORIES;

@SpringBootTest
class PublicationRevisionRaceTest extends PostgresIntegrationTest {

    @Inject
    private DSLContext dslContext;

    @Inject
    private JooqMappings jooqMappings;

    @Inject
    private MessageRepository messageRepository;

    @Inject
    private PublicationRepository publicationRepository;

    @Inject
    private PublicationProcessor publicationProcessor;

    @MockitoBean
    private MoeraClientFactory moeraClientFactory;

    @BeforeEach
    void clearDatabase() {
        dslContext.truncate(CHANNELS).restartIdentity().cascade().execute();
        dslContext.truncate(DESTINATIONS).restartIdentity().cascade().execute();
    }

    @Test
    void claimsOnlyDueDirtyPublicationWhoseMediaIsTerminalAndLeaseIsAvailable() {
        Fixture fixture = insertFixture();
        OffsetDateTime past = OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(1);
        OffsetDateTime future = OffsetDateTime.now(ZoneOffset.UTC).plusMinutes(5);
        insertPublication(fixture.mirrorId(), 2, 2, past, null, null);
        insertPublication(fixture.mirrorId(), 2, 1, future, null, null);
        long pending = insertPublication(fixture.mirrorId(), 2, 1, past, null, null);
        insertPublicationMedia(pending, fixture.mediaId(), PENDING, null, false);
        long compression = insertPublication(fixture.mirrorId(), 2, 1, past, null, null);
        insertPublicationMedia(compression, fixture.mediaId(), PENDING, "original-id", true);
        long leased = insertPublication(
            fixture.mirrorId(), 2, 1, past, UUID.randomUUID(), future
        );
        long ready = insertPublication(fixture.mirrorId(), 3, 2, past, null, null);
        insertPublicationMedia(ready, fixture.mediaId(), UPLOADED, "media-id", false);

        List<PublicationClaim> claims = publicationRepository.claimReady(10, Duration.ofMinutes(5));

        assertThat(claims).singleElement().satisfies(claim -> {
            assertThat(claim.publicationId()).isEqualTo(ready);
            assertThat(claim.targetRevision()).isEqualTo(3);
            assertThat(claim.attempts()).isEqualTo(1);
            assertThat(claim.processingToken()).isNotNull();
        });
        assertThat(dslContext.select(PUBLICATIONS.PROCESSING_TOKEN)
            .from(PUBLICATIONS)
            .where(PUBLICATIONS.ID.eq(leased))
            .fetchSingle(PUBLICATIONS.PROCESSING_TOKEN)).isNotNull();
        assertThat(publicationRepository.claimReady(10, Duration.ofMinutes(5))).isEmpty();
    }

    @Test
    void waitsForFirstProfileSynchronizationBeforeClaimingNewPublication() {
        Fixture fixture = insertFixture(true, null);
        long publicationId = insertPublication(
            fixture.mirrorId(),
            1,
            null,
            OffsetDateTime.now(ZoneOffset.UTC).minusSeconds(1),
            null,
            null
        );

        assertThat(publicationRepository.claimReady(1, Duration.ofMinutes(5))).isEmpty();

        dslContext.update(DESTINATIONS)
            .set(DESTINATIONS.PROFILE_FINGERPRINT, "profile-fingerprint")
            .where(DESTINATIONS.ID.eq(fixture.destinationId()))
            .execute();

        assertThat(publicationRepository.claimReady(1, Duration.ofMinutes(5)))
            .singleElement()
            .extracting(PublicationClaim::publicationId)
            .isEqualTo(publicationId);
    }

    @Test
    void claimsNewPublicationWhenProfileSynchronizationIsDisabled() {
        Fixture fixture = insertFixture(false, null);
        long publicationId = insertPublication(
            fixture.mirrorId(),
            1,
            null,
            OffsetDateTime.now(ZoneOffset.UTC).minusSeconds(1),
            null,
            null
        );

        assertThat(publicationRepository.claimReady(1, Duration.ofMinutes(5)))
            .singleElement()
            .extracting(PublicationClaim::publicationId)
            .isEqualTo(publicationId);
    }

    @Test
    void claimsExistingPostingWithoutSuccessfulProfileSynchronization() {
        Fixture fixture = insertFixture(true, null);
        long publicationId = insertPublication(
            fixture.mirrorId(),
            2,
            1,
            OffsetDateTime.now(ZoneOffset.UTC).minusSeconds(1),
            null,
            null
        );
        dslContext.update(PUBLICATIONS)
            .set(PUBLICATIONS.DESTINATION_POST_ID, "existing-post")
            .where(PUBLICATIONS.ID.eq(publicationId))
            .execute();

        assertThat(publicationRepository.claimReady(1, Duration.ofMinutes(5)))
            .singleElement()
            .extracting(PublicationClaim::publicationId)
            .isEqualTo(publicationId);
    }

    @Test
    void reclaimsExpiredLeaseWithNewTokenAndIncrementedAttempt() {
        Fixture fixture = insertFixture();
        UUID expiredToken = UUID.randomUUID();
        long publicationId = insertPublication(
            fixture.mirrorId(),
            4,
            3,
            OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(2),
            expiredToken,
            OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(1)
        );
        dslContext.update(PUBLICATIONS)
            .set(PUBLICATIONS.ATTEMPTS, 2)
            .set(PUBLICATIONS.FAILURE_TYPE, "failure.Type")
            .set(PUBLICATIONS.FAILURE_STARTED_AT, OffsetDateTime.now(ZoneOffset.UTC).minusHours(2))
            .where(PUBLICATIONS.ID.eq(publicationId))
            .execute();

        PublicationClaim claim = publicationRepository.claimReady(1, Duration.ofMinutes(5)).getFirst();

        assertThat(claim.publicationId()).isEqualTo(publicationId);
        assertThat(claim.targetRevision()).isEqualTo(4);
        assertThat(claim.attempts()).isEqualTo(3);
        assertThat(claim.processingToken()).isNotEqualTo(expiredToken);
        assertThat(claim.failureSeries().type()).isEqualTo("failure.Type");
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void retriesLostCreateResponseAndDeliversInterveningEdits(boolean edited) {
        Fixture fixture = insertFixture();
        long publicationId = insertPublication(fixture.mirrorId(), 0, null, OffsetDateTime.now().minusMinutes(1),
            null, null);
        dslContext.update(MESSAGES).set(MESSAGES.BODY, "Original").execute();
        dslContext.insertInto(PUBLICATION_MESSAGES)
            .set(PUBLICATION_MESSAGES.PUBLICATION_ID, publicationId)
            .set(PUBLICATION_MESSAGES.MESSAGE_ID, fixture.messageId())
            .set(PUBLICATION_MESSAGES.POSITION, 0).execute();
        List<String> createKeys = new ArrayList<>();
        Map<String, String> updates = new LinkedHashMap<>();
        when(moeraClientFactory.create(any())).thenReturn(nodeLosingFirstCreateResponse(createKeys, updates));

        var lease = Duration.ofMinutes(5);
        var first = publicationRepository.claimReady(1, lease).getFirst();
        publicationProcessor.process(first);
        var pending = dslContext.selectFrom(PUBLICATIONS).fetchSingle();
        assertThat(pending.getDestinationPostId()).isNull();
        assertThat(pending.getCreateIdempotencyKey()).isNotNull();
        String key = pending.getCreateIdempotencyKey().toString();
        dslContext.update(DESTINATIONS).setNull(DESTINATIONS.NEXT_CREATE_AT).execute();
        if (edited) {
            dslContext.update(MESSAGES).set(MESSAGES.BODY, "Edited").set(MESSAGES.PINNED, true).execute();
            publicationRepository.reviseForMessage(fixture.messageId());
        } else {
            dslContext.update(PUBLICATIONS).set(PUBLICATIONS.NEXT_ATTEMPT_AT, OffsetDateTime.now().minusMinutes(1))
                .execute();
        }
        var retry = publicationRepository.claimReady(1, lease).getFirst();
        assertThat(retry.processingToken()).isNotEqualTo(first.processingToken());
        publicationProcessor.process(retry);

        assertThat(createKeys).containsExactly(key, key);
        var recovered = dslContext.selectFrom(PUBLICATIONS).fetchSingle();
        assertThat(recovered.getDestinationPostId()).isEqualTo("post");
        assertThat(recovered.getCreateIdempotencyKey()).isNull();
        assertThat(recovered.getCreateRevision()).isNull();
        if (edited) {
            publicationProcessor.process(publicationRepository.claimReady(1, lease).getFirst());
            assertThat(updates.get("/moera/api/postings/post")).contains("Edited");
            assertThat(updates.get("/moera/api/stories/story")).contains("\"pinned\":true");
        }
        assertThat(dslContext.selectFrom(PUBLICATIONS).fetchSingle().getPublishedRevision()).isEqualTo(edited ? 1 : 0);
        assertThat(publicationRepository.claimReady(1, lease)).isEmpty();
    }

    @Test
    void recoversTheSameCreateKeyAfterLeaseExpiryAndRejectsTheStaleWorker() {
        Fixture fixture = insertFixture();
        var past = OffsetDateTime.now().minusMinutes(1);
        insertPublication(fixture.mirrorId(), 0, null, past, null, null);
        insertPublication(fixture.mirrorId(), 0, null, past, null, null);
        var abandoned = publicationRepository.claimReady(1, Duration.ZERO).getFirst();
        UUID key = publicationRepository.prepareCreate(abandoned).orElseThrow();

        var claimed = publicationRepository.claimReady(2, Duration.ofMinutes(5));
        assertThat(claimed.getFirst().publicationId()).isEqualTo(abandoned.publicationId());
        assertThat(publicationRepository.prepareCreate(abandoned)).isEmpty();
        assertThat(publicationRepository.prepareCreate(claimed.getFirst())).contains(key);
        assertThat(publicationRepository.prepareCreate(claimed.getLast()).orElseThrow()).isNotEqualTo(key);
    }

    @Test
    void completesOnlyCapturedRevisionWhenSourceChangesAfterSnapshot() {
        long channelId = insertChannel();
        IngestResult ingestResult = messageRepository.ingest(channelId, sourceMessage("Old body", false, hash(3)));
        long destinationId = insertDestination();
        long mirrorId = insertMirror(channelId, destinationId);
        Message message = jooqMappings.message(dslContext.selectFrom(MESSAGES)
            .where(MESSAGES.ID.eq(ingestResult.messageId()))
            .fetchSingle());
        publicationRepository.create(mirrorId, List.of(message));
        long publicationId = dslContext.select(PUBLICATIONS.ID).from(PUBLICATIONS)
            .fetchSingle(PUBLICATIONS.ID);
        dslContext.update(PUBLICATIONS)
            .set(PUBLICATIONS.REVISION, 5)
            .set(PUBLICATIONS.DESTINATION_POST_ID, "existing-post")
            .set(PUBLICATIONS.DESTINATION_PINNED, false)
            .set(PUBLICATIONS.NEXT_ATTEMPT_AT, OffsetDateTime.now(ZoneOffset.UTC).minusSeconds(1))
            .set(PUBLICATIONS.FAILURE_TYPE, "failure.Type")
            .set(PUBLICATIONS.FAILURE_STARTED_AT, OffsetDateTime.now(ZoneOffset.UTC).minusHours(1))
            .where(PUBLICATIONS.ID.eq(publicationId))
            .execute();
        dslContext.insertInto(PUBLICATION_STORIES)
            .set(PUBLICATION_STORIES.PUBLICATION_ID, publicationId)
            .set(PUBLICATION_STORIES.FEED_NAME, "timeline")
            .set(PUBLICATION_STORIES.STORY_ID, "story-1")
            .execute();
        dslContext.update(PUBLICATION_MEDIA)
            .set(PUBLICATION_MEDIA.STATUS, UPLOADED)
            .set(PUBLICATION_MEDIA.DESTINATION_MEDIA_ID, "uploaded-id")
            .set(PUBLICATION_MEDIA.DESTINATION_HASH, "uploaded-hash")
            .setNull(PUBLICATION_MEDIA.NEXT_ATTEMPT_AT)
            .execute();
        PublicationClaim claim = publicationRepository.claimReady(1, Duration.ofMinutes(5)).getFirst();

        PublicationContext context = publicationRepository.loadContext(publicationId, claim.targetRevision());
        messageRepository.ingest(channelId, sourceMessage("New body", true, hash(4)));
        boolean completed = publicationRepository.updated(
            publicationId,
            claim.processingToken(),
            claim.targetRevision(),
            new PublicationDestinationState(false, Map.of("timeline", "story-1"))
        );

        assertThat(completed).isTrue();
        assertThat(context.targetRevision()).isEqualTo(5);
        assertThat(context.destinationPostId()).isEqualTo("existing-post");
        assertThat(context.destinationPinned()).isFalse();
        assertThat(context.destinationStoryIds()).containsEntry("timeline", "story-1");
        assertThat(context.mirrorFeeds()).containsExactly("timeline");
        assertThat(context.members()).singleElement().satisfies(member -> {
            assertThat(member.message().body()).isEqualTo("Old body");
            assertThat(member.message().pinned()).isFalse();
            assertThat(member.message().sourceData().path("version").asText()).isEqualTo("old");
            assertThat(member.linkPreviews()).singleElement().satisfies(preview -> {
                assertThat(preview.url()).isEqualTo("https://example.com/article");
                assertThat(preview.imageMediaId()).isEqualTo(context.media().getFirst().media().id());
            });
        });
        assertThat(context.media()).singleElement().satisfies(delivered -> {
            assertThat(delivered.destinationMediaId()).isEqualTo("uploaded-id");
            assertThat(delivered.destinationMediaHash()).isEqualTo("uploaded-hash");
        });
        var publication = dslContext.selectFrom(PUBLICATIONS)
            .where(PUBLICATIONS.ID.eq(publicationId))
            .fetchSingle();
        assertThat(publication.getRevision()).isEqualTo(6);
        assertThat(publication.getPublishedRevision()).isEqualTo(5);
        assertThat(publication.getNextAttemptAt()).isNotNull();
        assertThat(publication.getFailureType()).isNull();
        assertThat(publication.getFailureStartedAt()).isNull();
        assertThat(publication.getProcessingToken()).isNull();
    }

    @Test
    void rejectsSnapshotWhenClaimedRevisionAlreadyAdvanced() {
        Fixture fixture = insertFixture();
        long publicationId = insertPublication(
            fixture.mirrorId(),
            5,
            4,
            OffsetDateTime.now(ZoneOffset.UTC).minusSeconds(1),
            null,
            null
        );
        PublicationClaim claim = publicationRepository.claimReady(1, Duration.ofMinutes(5)).getFirst();
        dslContext.update(PUBLICATIONS)
            .set(PUBLICATIONS.REVISION, 6)
            .where(PUBLICATIONS.ID.eq(publicationId))
            .execute();

        assertThatThrownBy(() -> publicationRepository.loadContext(publicationId, claim.targetRevision()))
            .isInstanceOf(PublicationSnapshotChangedException.class);
    }

    @Test
    void oldFatalFailureReleasesLeaseWithoutOverwritingNewRevisionSchedule() {
        Fixture fixture = insertFixture();
        long publicationId = insertPublication(
            fixture.mirrorId(),
            5,
            4,
            OffsetDateTime.now(ZoneOffset.UTC).minusSeconds(1),
            null,
            null
        );
        dslContext.insertInto(PUBLICATION_MESSAGES)
            .set(PUBLICATION_MESSAGES.PUBLICATION_ID, publicationId)
            .set(PUBLICATION_MESSAGES.MESSAGE_ID, fixture.messageId())
            .set(PUBLICATION_MESSAGES.POSITION, 0)
            .execute();
        PublicationClaim claim = publicationRepository.claimReady(1, Duration.ofMinutes(5)).getFirst();

        publicationRepository.reviseForMessage(fixture.messageId());
        boolean failed = publicationRepository.fail(
            publicationId,
            claim.processingToken(),
            claim.targetRevision(),
            "temporary failure",
            new FailureSeries("failure.Type", Instant.now().minus(Duration.ofDays(1)))
        );

        assertThat(failed).isFalse();
        var publication = dslContext.selectFrom(PUBLICATIONS)
            .where(PUBLICATIONS.ID.eq(publicationId))
            .fetchSingle();
        assertThat(publication.getRevision()).isEqualTo(6);
        assertThat(publication.getNextAttemptAt()).isNotNull();
        assertThat(publication.getLastError()).isNull();
        assertThat(publication.getFailureType()).isNull();
        assertThat(publication.getFailureStartedAt()).isNull();
        assertThat(publication.getProcessingToken()).isNull();
        assertThat(publication.getProcessingUntil()).isNull();
    }

    @Test
    void retainsUploadedAttachmentWhenTheCreateResponseArrivesAfterAProtectedDeletion() {
        Fixture fixture = insertFixture();
        publicationRepository.create(fixture.mirrorId(), messageRepository.findUnassignedForMirror(fixture.mirrorId()));
        dslContext.update(PUBLICATION_MEDIA)
            .set(PUBLICATION_MEDIA.STATUS, UPLOADED)
            .set(PUBLICATION_MEDIA.DESTINATION_MEDIA_ID, "upload")
            .set(PUBLICATION_MEDIA.DESTINATION_HASH, "hash")
            .setNull(PUBLICATION_MEDIA.NEXT_ATTEMPT_AT).execute();
        var claim = publicationRepository.claimReady(1, Duration.ofMinutes(5)).getFirst();
        var sent = publicationRepository.loadContext(claim.publicationId(), claim.targetRevision());
        assertThat(sent.media()).hasSize(1);

        messageRepository.markDeleted(sent.members().getFirst().message().channelId(), "message-1");
        assertThat(publicationRepository.created(sent, claim.processingToken(),
            new CreatedPosting("post", Instant.now().minus(Duration.ofDays(2)), Map.of()), false)).isTrue();

        var next = publicationRepository.loadContext(claim.publicationId(), claim.targetRevision() + 1);
        assertThat(next.members().getFirst().message().deleted()).isFalse();
        assertThat(next.media()).extracting(PublicationContext.DeliveredMedia::destinationMediaId)
            .containsExactly("upload");
    }

    @Test
    void createAndDeleteCompletionsPersistDestinationStateConditionallyByToken() {
        Fixture fixture = insertFixture();
        long publicationId = insertPublication(
            fixture.mirrorId(),
            1,
            0,
            OffsetDateTime.now(ZoneOffset.UTC).minusSeconds(1),
            null,
            null
        );
        PublicationClaim createClaim = publicationRepository.claimReady(1, Duration.ofMinutes(5)).getFirst();
        UUID firstKey = publicationRepository.prepareCreate(createClaim).orElseThrow();
        Instant createdAt = Instant.parse("2026-10-03T11:00:00Z");

        boolean created = publicationRepository.created(
            publicationRepository.loadContext(publicationId, createClaim.targetRevision()),
            createClaim.processingToken(),
            new CreatedPosting("posting-1", createdAt, Map.of("timeline", "story-1")),
            true
        );

        assertThat(created).isTrue();
        var afterCreate = dslContext.selectFrom(PUBLICATIONS)
            .where(PUBLICATIONS.ID.eq(publicationId))
            .fetchSingle();
        assertThat(afterCreate.getDestinationPostId()).isEqualTo("posting-1");
        assertThat(afterCreate.getDestinationCreatedAt().toInstant()).isEqualTo(createdAt);
        assertThat(afterCreate.getDestinationPinned()).isTrue();
        assertThat(dslContext.selectFrom(PUBLICATION_STORIES).fetchSingle().getStoryId()).isEqualTo("story-1");
        assertThat(afterCreate.getPublishedRevision()).isEqualTo(1);
        assertThat(afterCreate.getNextAttemptAt()).isNull();
        assertThat(afterCreate.getAttempts()).isZero();

        dslContext.update(PUBLICATIONS)
            .set(PUBLICATIONS.REVISION, 2)
            .set(PUBLICATIONS.NEXT_ATTEMPT_AT, OffsetDateTime.now(ZoneOffset.UTC).minusSeconds(1))
            .where(PUBLICATIONS.ID.eq(publicationId))
            .execute();
        PublicationClaim deleteClaim = publicationRepository.claimReady(1, Duration.ofMinutes(5)).getFirst();
        assertThat(publicationRepository.deleted(
            publicationId,
            UUID.randomUUID(),
            deleteClaim.targetRevision(),
            new PublicationDestinationState(null, Map.of())
        )).isFalse();

        boolean deleted = publicationRepository.deleted(
            publicationId,
            deleteClaim.processingToken(),
            deleteClaim.targetRevision(),
            new PublicationDestinationState(null, Map.of())
        );

        assertThat(deleted).isTrue();
        var afterDelete = dslContext.selectFrom(PUBLICATIONS)
            .where(PUBLICATIONS.ID.eq(publicationId))
            .fetchSingle();
        assertThat(afterDelete.getDestinationPostId()).isNull();
        assertThat(afterDelete.getDestinationCreatedAt()).isNull();
        assertThat(afterDelete.getDestinationPinned()).isNull();
        assertThat(dslContext.fetchCount(PUBLICATION_STORIES)).isZero();
        assertThat(afterDelete.getPublishedRevision()).isEqualTo(2);
        assertThat(afterDelete.getNextAttemptAt()).isNull();

        dslContext.update(PUBLICATIONS)
            .set(PUBLICATIONS.REVISION, 3)
            .set(PUBLICATIONS.NEXT_ATTEMPT_AT, OffsetDateTime.now().minusMinutes(1))
            .where(PUBLICATIONS.ID.eq(publicationId))
            .execute();
        var recreate = publicationRepository.claimReady(1, Duration.ofMinutes(5)).getFirst();
        assertThat(publicationRepository.prepareCreate(recreate).orElseThrow()).isNotEqualTo(firstKey);
    }

    private MoeraNode nodeLosingFirstCreateResponse(List<String> createKeys, Map<String, String> updates) {
        return new MoeraNode((url, method, headers, body, file, contentType) -> {
            String path = URI.create(url).getPath();
            var keys = headers.stream().filter(header -> header.name().equalsIgnoreCase("Idempotency-Key"))
                .map(Header::value).toList();
            if (method.equals("POST")) {
                assertThat(path).isEqualTo("/moera/api/postings");
                assertThat(keys).hasSize(1);
                createKeys.add(keys.getFirst());
                if (createKeys.size() == 1) {
                    throw new IOException("Response lost after creation");
                }
                return response("""
                    {"id":"post","createdAt":1700000000,"feedReferences":[{"feedName":"timeline","storyId":"story"}]}
                    """);
            }
            assertThat(keys).isEmpty();
            if (method.equals("PUT")) {
                updates.put(path, body);
                return response("{}");
            }
            return switch (path) {
                case "/moera/api/features" -> response("{\"posting\":{\"sourceFormats\":[\"html\"]}}");
                case "/moera/api/settings/node" -> response("[{\"name\":\"media.max-size\",\"value\":\"1024\"}]");
                case "/moera/api/settings/client" -> response("[]");
                default -> throw new AssertionError(path);
            };
        }, "https://destination.example");
    }

    private Response response(String body) throws IOException {
        Response response = mock(Response.class);
        when(response.code()).thenReturn(200);
        when(response.body()).thenReturn(body);
        return response;
    }

    private Fixture insertFixture() {
        return insertFixture(true, "profile-fingerprint");
    }

    private Fixture insertFixture(boolean profileSync, String profileFingerprint) {
        long channelId = insertChannel();
        long messageId = dslContext.insertInto(MESSAGES)
            .set(MESSAGES.CHANNEL_ID, channelId)
            .set(MESSAGES.SOURCE_ID, "message-1")
            .set(MESSAGES.PUBLISHED_AT, OffsetDateTime.now(ZoneOffset.UTC))
            .set(MESSAGES.SOURCE_BODY_HASH, hash(1))
            .returningResult(MESSAGES.ID)
            .fetchSingle(MESSAGES.ID);
        long mediaId = dslContext.insertInto(MEDIA)
            .set(MEDIA.MESSAGE_ID, messageId)
            .set(MEDIA.SOURCE_ID, "media-1")
            .set(MEDIA.POSITION, 0)
            .set(MEDIA.SOURCE_HASH, hash(2))
            .returningResult(MEDIA.ID)
            .fetchSingle(MEDIA.ID);
        long destinationId = insertDestination(profileSync, profileFingerprint);
        long mirrorId = insertMirror(channelId, destinationId);
        return new Fixture(mirrorId, messageId, mediaId, destinationId);
    }

    private long insertChannel() {
        return dslContext.insertInto(CHANNELS)
            .set(CHANNELS.SOURCE_TYPE, TELEGRAM)
            .set(CHANNELS.SOURCE_ID, "channel-1")
            .set(CHANNELS.SOURCE_URI, "https://t.me/channel-1")
            .set(CHANNELS.ACCESS_STATE, GRANTED)
            .set(CHANNELS.SUBSCRIPTION_STATE, ACTIVE)
            .returningResult(CHANNELS.ID)
            .fetchSingle(CHANNELS.ID);
    }

    private long insertDestination() {
        return insertDestination(true, "profile-fingerprint");
    }

    private long insertDestination(boolean profileSync, String profileFingerprint) {
        return dslContext.insertInto(DESTINATIONS)
            .set(DESTINATIONS.NODE_NAME, "destination.example")
            .set(DESTINATIONS.PROFILE_SYNC, profileSync)
            .set(DESTINATIONS.PROFILE_FINGERPRINT, profileFingerprint)
            .returningResult(DESTINATIONS.ID)
            .fetchSingle(DESTINATIONS.ID);
    }

    private long insertMirror(long channelId, long destinationId) {
        return dslContext.insertInto(MIRRORS)
            .set(MIRRORS.CHANNEL_ID, channelId)
            .set(MIRRORS.DESTINATION_ID, destinationId)
            .set(MIRRORS.FEEDS, new String[] { "timeline" })
            .returningResult(MIRRORS.ID)
            .fetchSingle(MIRRORS.ID);
    }

    private SourceMessage sourceMessage(String body, boolean pinned, byte[] bodyHash) {
        return new SourceMessage(
            "message-1",
            false,
            pinned,
            Instant.parse("2026-08-27T12:00:00Z"),
            body,
            BodyFormat.HTML,
            bodyHash,
            JsonNodeFactory.instance.objectNode().put("version", body.startsWith("Old") ? "old" : "new"),
            List.of(new SourceMedia(
                "media-1",
                0,
                "image/jpeg",
                "image.jpg",
                100L,
                hash(2),
                JsonNodeFactory.instance.objectNode()
            )),
            List.of(new SourceLinkPreview(
                "Example",
                "https://example.com/article",
                "Article",
                "Description",
                Instant.parse("2026-08-27T11:00:00Z"),
                "media-1"
            ))
        );
    }

    private long insertPublication(
        long mirrorId,
        int revision,
        Integer publishedRevision,
        OffsetDateTime nextAttemptAt,
        UUID processingToken,
        OffsetDateTime processingUntil
    ) {
        return dslContext.insertInto(PUBLICATIONS)
            .set(PUBLICATIONS.MIRROR_ID, mirrorId)
            .set(PUBLICATIONS.REVISION, revision)
            .set(PUBLICATIONS.PUBLISHED_REVISION, publishedRevision)
            .set(PUBLICATIONS.NEXT_ATTEMPT_AT, nextAttemptAt)
            .set(PUBLICATIONS.PROCESSING_TOKEN, processingToken)
            .set(PUBLICATIONS.PROCESSING_UNTIL, processingUntil)
            .returningResult(PUBLICATIONS.ID)
            .fetchSingle(PUBLICATIONS.ID);
    }

    private void insertPublicationMedia(
        long publicationId,
        long mediaId,
        org.moera.importer.persistence.jooq.enums.PublicationMediaStatus status,
        String destinationMediaId,
        boolean compressionPending
    ) {
        dslContext.insertInto(PUBLICATION_MEDIA)
            .set(PUBLICATION_MEDIA.PUBLICATION_ID, publicationId)
            .set(PUBLICATION_MEDIA.MEDIA_ID, mediaId)
            .set(PUBLICATION_MEDIA.STATUS, status)
            .set(PUBLICATION_MEDIA.DESTINATION_MEDIA_ID, destinationMediaId)
            .set(PUBLICATION_MEDIA.COMPRESSION_PENDING, compressionPending)
            .execute();
    }

    private byte[] hash(int firstByte) {
        byte[] hash = new byte[32];
        hash[0] = (byte) firstByte;
        return hash;
    }

    private record Fixture(long mirrorId, long messageId, long mediaId, long destinationId) {
    }

}
