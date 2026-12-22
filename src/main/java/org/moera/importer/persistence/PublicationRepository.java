package org.moera.importer.persistence;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import jakarta.inject.Inject;

import org.jooq.DSLContext;
import org.moera.importer.application.FailureSeries;
import org.moera.importer.model.Message;
import org.moera.importer.moera.CreatedPosting;
import org.moera.importer.observability.ImportMetrics;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import static org.moera.importer.persistence.jooq.tables.PublicationMessages.PUBLICATION_MESSAGES;
import static org.moera.importer.persistence.jooq.tables.PublicationMessageStates.PUBLICATION_MESSAGE_STATES;
import static org.moera.importer.persistence.jooq.tables.PublicationMedia.PUBLICATION_MEDIA;
import static org.moera.importer.persistence.jooq.tables.Publications.PUBLICATIONS;
import static org.moera.importer.persistence.jooq.tables.PublicationStories.PUBLICATION_STORIES;
import static org.moera.importer.persistence.jooq.tables.Destinations.DESTINATIONS;
import static org.moera.importer.persistence.jooq.tables.Media.MEDIA;
import static org.moera.importer.persistence.jooq.tables.MessageLinkPreviews.MESSAGE_LINK_PREVIEWS;
import static org.moera.importer.persistence.jooq.tables.Messages.MESSAGES;
import static org.moera.importer.persistence.jooq.tables.Mirrors.MIRRORS;
import static org.jooq.impl.DSL.notExists;
import static org.jooq.impl.DSL.coalesce;
import static org.jooq.impl.DSL.falseCondition;
import static org.jooq.impl.DSL.selectOne;
import static org.jooq.impl.DSL.when;
import static org.moera.importer.persistence.jooq.enums.PublicationMediaStatus.PENDING;
import static org.moera.importer.persistence.jooq.enums.PublicationMediaStatus.UPLOADED;

@Repository
public class PublicationRepository {

    @Inject
    private Clock clock;

    @Inject
    private DSLContext dslContext;

    @Inject
    private JooqMappings jooqMappings;

    @Inject
    private ImportMetrics importMetrics;

    @Inject
    private PublicationMediaRepository publicationMediaRepository;

    @Inject
    private PublicationRepublishRepository publicationRepublishRepository;

    @Transactional
    public List<PublicationClaim> claimReady(int limit, Duration lease) {
        Instant now = clock.instant();
        var records = dslContext.select(
                PUBLICATIONS.ID,
                PUBLICATIONS.REVISION,
                PUBLICATIONS.ATTEMPTS,
                PUBLICATIONS.FAILURE_TYPE,
                PUBLICATIONS.FAILURE_STARTED_AT,
                PUBLICATIONS.PROCESSING_UNTIL
            )
            .from(PUBLICATIONS)
            .where(PUBLICATIONS.REVISION.isDistinctFrom(PUBLICATIONS.PUBLISHED_REVISION))
            .and(PUBLICATIONS.REPUBLISH_OWNER_ID.isNull())
            .and(PUBLICATIONS.NEXT_ATTEMPT_AT.le(jooqMappings.offsetDateTime(now)))
            .and(PUBLICATIONS.PROCESSING_UNTIL.isNull()
                .or(PUBLICATIONS.PROCESSING_UNTIL.le(jooqMappings.offsetDateTime(now))))
            .and(PUBLICATIONS.DESTINATION_POST_ID.isNotNull()
                .or(PUBLICATIONS.REPUBLISH_NODE_NAME.isNotNull()).or(notExists(selectOne()
                .from(MIRRORS)
                .join(DESTINATIONS).on(DESTINATIONS.ID.eq(MIRRORS.DESTINATION_ID))
                .where(MIRRORS.ID.eq(PUBLICATIONS.MIRROR_ID))
                .and(DESTINATIONS.PROFILE_SYNC.isTrue())
                .and(DESTINATIONS.PROFILE_FINGERPRINT.isNull()))))
            .and(notExists(selectOne()
                .from(PUBLICATION_MEDIA)
                .where(PUBLICATION_MEDIA.PUBLICATION_ID.eq(PUBLICATIONS.ID))
                .and(PUBLICATION_MEDIA.STATUS.eq(PENDING))))
            .orderBy(PUBLICATIONS.NEXT_ATTEMPT_AT, PUBLICATIONS.ID)
            .limit(limit)
            .forUpdate()
            .skipLocked()
            .fetch();
        importMetrics.leaseReclaimed(
            "publication",
            (int) records.stream().filter(record -> record.get(PUBLICATIONS.PROCESSING_UNTIL) != null).count()
        );
        return records.stream().map(record -> {
            long publicationId = record.get(PUBLICATIONS.ID);
            int targetRevision = record.get(PUBLICATIONS.REVISION);
            int attempts = record.get(PUBLICATIONS.ATTEMPTS) + 1;
            UUID processingToken = UUID.randomUUID();
            dslContext.update(PUBLICATIONS)
                .set(PUBLICATIONS.ATTEMPTS, attempts)
                .set(PUBLICATIONS.PROCESSING_TOKEN, processingToken)
                .set(PUBLICATIONS.PROCESSING_UNTIL, jooqMappings.offsetDateTime(now.plus(lease)))
                .set(PUBLICATIONS.UPDATED_AT, jooqMappings.offsetDateTime(now))
                .where(PUBLICATIONS.ID.eq(publicationId))
                .execute();
            return new PublicationClaim(
                publicationId,
                targetRevision,
                processingToken,
                attempts,
                failureSeries(
                    record.get(PUBLICATIONS.FAILURE_TYPE),
                    record.get(PUBLICATIONS.FAILURE_STARTED_AT)
                )
            );
        }).toList();
    }

    @Transactional
    public PublicationContext loadContext(long publicationId, int targetRevision) {
        var publication = dslContext.selectFrom(PUBLICATIONS)
            .where(PUBLICATIONS.ID.eq(publicationId))
            .forUpdate()
            .fetchSingle();
        if (publication.getRevision() != targetRevision) {
            throw new PublicationSnapshotChangedException();
        }
        var mirror = dslContext.selectFrom(MIRRORS)
            .where(MIRRORS.ID.eq(publication.getMirrorId()))
            .fetchSingle();
        var destination = dslContext.selectFrom(DESTINATIONS)
            .where(DESTINATIONS.ID.eq(mirror.getDestinationId()))
            .fetchSingle();

        List<Message> messages = dslContext.select(MESSAGES.fields())
            .select(PUBLICATION_MESSAGE_STATES.DELETED)
            .from(PUBLICATION_MESSAGE_STATES)
            .join(MESSAGES).on(MESSAGES.ID.eq(PUBLICATION_MESSAGE_STATES.MESSAGE_ID))
            .where(PUBLICATION_MESSAGE_STATES.PUBLICATION_ID.in(dslContext.select(PUBLICATIONS.ID).from(PUBLICATIONS)
                .where(PUBLICATIONS.ID.eq(publicationId)).or(PUBLICATIONS.REPUBLISH_OWNER_ID.eq(publicationId))))
            .orderBy(PUBLICATION_MESSAGE_STATES.PUBLICATION_ID, PUBLICATION_MESSAGE_STATES.POSITION)
            .fetch(record -> jooqMappings.message(record.into(MESSAGES), record.get(PUBLICATION_MESSAGE_STATES.DELETED)));
        Map<Long, List<MessageLinkPreview>> previewsByMessage = loadPreviews(messages);
        List<PublicationContext.Member> members = messages.stream()
            .map(message -> new PublicationContext.Member(
                message, previewsByMessage.getOrDefault(message.id(), List.of())
            ))
            .toList();

        List<PublicationContext.DeliveredMedia> media = dslContext.select(MEDIA.fields())
            .select(PUBLICATION_MEDIA.DESTINATION_MEDIA_ID, PUBLICATION_MEDIA.DESTINATION_HASH)
            .from(PUBLICATION_MEDIA)
            .join(MEDIA).on(MEDIA.ID.eq(PUBLICATION_MEDIA.MEDIA_ID))
            .join(PUBLICATION_MESSAGES)
                .on(PUBLICATION_MESSAGES.PUBLICATION_ID.eq(PUBLICATION_MEDIA.PUBLICATION_ID))
                .and(PUBLICATION_MESSAGES.MESSAGE_ID.eq(MEDIA.MESSAGE_ID))
            .where(PUBLICATION_MEDIA.PUBLICATION_ID.eq(publicationId))
            .and(PUBLICATION_MEDIA.STATUS.eq(UPLOADED))
            .orderBy(PUBLICATION_MESSAGES.POSITION, MEDIA.POSITION)
            .fetch(record -> new PublicationContext.DeliveredMedia(
                jooqMappings.media(record.into(MEDIA)),
                record.get(PUBLICATION_MEDIA.DESTINATION_MEDIA_ID),
                requiredMediaHash(record.get(PUBLICATION_MEDIA.DESTINATION_HASH))
            ));
        return new PublicationContext(
            publicationId,
            targetRevision,
            jooqMappings.destination(destination),
            List.of(mirror.getFeeds()),
            publication.getDestinationPostId(),
            publication.getDestinationPinned(),
            destinationStories(publicationId),
            members,
            media,
            publication.getRepublishNodeName() != null ? new RepublishState(
                publication.getRepublishNodeName(), publication.getRepublishPostId(),
                jooqMappings.instant(publication.getRepublishRequestedAt()),
                List.of(publication.getRepublishLookupUris()), publication.getRepublishDeleting()
            ) : null
        );
    }

    public Optional<UUID> prepareCreate(PublicationClaim claim) {
        return dslContext.update(PUBLICATIONS)
            .set(PUBLICATIONS.CREATE_IDEMPOTENCY_KEY, coalesce(PUBLICATIONS.CREATE_IDEMPOTENCY_KEY, UUID.randomUUID()))
            .set(PUBLICATIONS.CREATE_REVISION, coalesce(PUBLICATIONS.CREATE_REVISION, claim.targetRevision()))
            .where(PUBLICATIONS.ID.eq(claim.publicationId()))
            .and(PUBLICATIONS.PROCESSING_TOKEN.eq(claim.processingToken()))
            .and(PUBLICATIONS.DESTINATION_POST_ID.isNull())
            .returningResult(PUBLICATIONS.CREATE_IDEMPOTENCY_KEY)
            .fetchOptional(PUBLICATIONS.CREATE_IDEMPOTENCY_KEY);
    }

    @Transactional
    public boolean created(PublicationContext sent, UUID token, CreatedPosting created, boolean pinned) {
        long publicationId = sent.publicationId();
        if (!complete(publicationId, token, sent.targetRevision(), created, true,
            new PublicationDestinationState(pinned, created.storyIds()))) {
            return false;
        }
        if (dslContext.fetchExists(PUBLICATION_MESSAGES, PUBLICATION_MESSAGES.PUBLICATION_ID.eq(publicationId)
            .and(PUBLICATION_MESSAGES.DELETION_CUTOFF.isNotNull()))) {
            // A first create can cross a source deletion. Only members present in the sent post can be retained.
            List<Long> omitted = sent.members().stream().map(PublicationContext.Member::message)
                .filter(Message::deleted).map(Message::id).toList();
            dslContext.update(PUBLICATION_MESSAGES).setNull(PUBLICATION_MESSAGES.DELETION_CUTOFF)
                .where(PUBLICATION_MESSAGES.PUBLICATION_ID.eq(publicationId))
                .and(PUBLICATION_MESSAGES.MESSAGE_ID.in(omitted)).execute();
            publicationMediaRepository.synchronizeForPublication(publicationId, sent.media());
        }
        return true;
    }

    @Transactional
    public boolean updated(
        long publicationId,
        UUID token,
        int targetRevision,
        PublicationDestinationState destinationState
    ) {
        return complete(publicationId, token, targetRevision, null, false, destinationState);
    }

    @Transactional
    public boolean deleted(
        long publicationId,
        UUID token,
        int targetRevision,
        PublicationDestinationState destinationState
    ) {
        return complete(publicationId, token, targetRevision, null, true, destinationState);
    }

    @Transactional
    public boolean retry(
        long publicationId,
        UUID token,
        int targetRevision,
        Instant nextAttemptAt,
        String error,
        FailureSeries failureSeries
    ) {
        Instant now = clock.instant();
        return dslContext.update(PUBLICATIONS)
            .set(PUBLICATIONS.NEXT_ATTEMPT_AT, jooqMappings.offsetDateTime(
                publicationRepublishRepository.limitRetry(publicationId, nextAttemptAt)
            ))
            .set(PUBLICATIONS.LAST_ERROR, error)
            .set(PUBLICATIONS.FAILURE_TYPE, failureSeries != null ? failureSeries.type() : null)
            .set(
                PUBLICATIONS.FAILURE_STARTED_AT,
                failureSeries != null ? jooqMappings.offsetDateTime(failureSeries.startedAt()) : null
            )
            .setNull(PUBLICATIONS.PROCESSING_TOKEN)
            .setNull(PUBLICATIONS.PROCESSING_UNTIL)
            .set(PUBLICATIONS.UPDATED_AT, jooqMappings.offsetDateTime(now))
            .where(PUBLICATIONS.ID.eq(publicationId))
            .and(PUBLICATIONS.PROCESSING_TOKEN.eq(token))
            .and(PUBLICATIONS.REVISION.eq(targetRevision))
            .execute() == 1 || releaseChangedRevision(publicationId, token, targetRevision, now);
    }

    public boolean deferCreateRate(long publicationId, UUID token, Instant nextAttemptAt) {
        Instant now = clock.instant();
        return dslContext.update(PUBLICATIONS)
            .set(
                PUBLICATIONS.ATTEMPTS,
                when(PUBLICATIONS.ATTEMPTS.gt(0), PUBLICATIONS.ATTEMPTS.minus(1)).otherwise(0)
            )
            .set(PUBLICATIONS.NEXT_ATTEMPT_AT, jooqMappings.offsetDateTime(nextAttemptAt))
            .setNull(PUBLICATIONS.PROCESSING_TOKEN)
            .setNull(PUBLICATIONS.PROCESSING_UNTIL)
            .set(PUBLICATIONS.UPDATED_AT, jooqMappings.offsetDateTime(now))
            .where(PUBLICATIONS.ID.eq(publicationId))
            .and(PUBLICATIONS.PROCESSING_TOKEN.eq(token))
            .execute() == 1;
    }

    @Transactional
    public boolean fail(
        long publicationId,
        UUID token,
        int targetRevision,
        String error,
        FailureSeries failureSeries
    ) {
        Instant now = clock.instant();
        return dslContext.update(PUBLICATIONS)
            .setNull(PUBLICATIONS.NEXT_ATTEMPT_AT)
            .set(PUBLICATIONS.LAST_ERROR, error)
            .set(PUBLICATIONS.FAILURE_TYPE, failureSeries != null ? failureSeries.type() : null)
            .set(
                PUBLICATIONS.FAILURE_STARTED_AT,
                failureSeries != null ? jooqMappings.offsetDateTime(failureSeries.startedAt()) : null
            )
            .setNull(PUBLICATIONS.PROCESSING_TOKEN)
            .setNull(PUBLICATIONS.PROCESSING_UNTIL)
            .set(PUBLICATIONS.UPDATED_AT, jooqMappings.offsetDateTime(now))
            .where(PUBLICATIONS.ID.eq(publicationId))
            .and(PUBLICATIONS.PROCESSING_TOKEN.eq(token))
            .and(PUBLICATIONS.REVISION.eq(targetRevision))
            .execute() == 1 || releaseChangedRevision(publicationId, token, targetRevision, now);
    }

    @Transactional
    public void create(long mirrorId, List<Message> orderedMessages) {
        if (orderedMessages.isEmpty()) {
            throw new IllegalArgumentException("A publication requires at least one message");
        }
        for (var group : publicationRepublishRepository.groups(mirrorId, orderedMessages)) {
            createGroup(mirrorId, group);
        }
    }

    private void createGroup(long mirrorId, PublicationRepublishRepository.Group group) {
        List<Message> orderedMessages = group.messages();
        Instant now = clock.instant();
        long publicationId = dslContext.insertInto(PUBLICATIONS)
            .set(PUBLICATIONS.MIRROR_ID, mirrorId)
            .set(PUBLICATIONS.REVISION, 0)
            .setNull(PUBLICATIONS.PUBLISHED_REVISION)
            .set(PUBLICATIONS.NEXT_ATTEMPT_AT, jooqMappings.offsetDateTime(now))
            .returningResult(PUBLICATIONS.ID)
            .fetchSingle(PUBLICATIONS.ID);
        for (int position = 0; position < orderedMessages.size(); position++) {
            dslContext.insertInto(PUBLICATION_MESSAGES)
                .set(PUBLICATION_MESSAGES.PUBLICATION_ID, publicationId)
                .set(PUBLICATION_MESSAGES.MESSAGE_ID, orderedMessages.get(position).id())
                .set(PUBLICATION_MESSAGES.POSITION, position)
                .execute();
        }
        if (group.target() != null) {
            publicationRepublishRepository.initialize(publicationId, mirrorId, group.target());
        } else {
            publicationMediaRepository.synchronizeForPublication(publicationId);
        }
    }

    public void reviseForMessage(long messageId) {
        reviseForMessage(messageId, true);
    }

    @Transactional
    public void sourceDeleted(long messageId, Instant cutoff) {
        // Serialize this decision with delivery completion and story discovery on every affected destination.
        var deliveries = dslContext.select(PUBLICATION_MESSAGE_STATES.DELIVERY_ID).from(PUBLICATION_MESSAGE_STATES)
            .where(PUBLICATION_MESSAGE_STATES.MESSAGE_ID.eq(messageId));
        dslContext.select(PUBLICATIONS.ID).from(PUBLICATIONS).where(PUBLICATIONS.ID.in(deliveries))
            .orderBy(PUBLICATIONS.ID).forUpdate().fetch();
        var delivery = PUBLICATIONS.as("delivery");
        dslContext.update(PUBLICATION_MESSAGES)
            .set(PUBLICATION_MESSAGES.DELETION_CUTOFF, jooqMappings.offsetDateTime(cutoff))
            .from(PUBLICATIONS.join(delivery).on(delivery.ID.eq(coalesce(PUBLICATIONS.REPUBLISH_OWNER_ID,
                PUBLICATIONS.ID))))
            .where(PUBLICATION_MESSAGES.PUBLICATION_ID.eq(PUBLICATIONS.ID))
            .and(PUBLICATION_MESSAGES.MESSAGE_ID.eq(messageId))
            .and(delivery.DESTINATION_CREATED_AT.isNotNull().or(delivery.LEGACY_PROTECTION_CUTOFF.isNotNull())
                .or(delivery.REPUBLISH_REQUESTED_AT.isNotNull())
                .or(delivery.REPUBLISH_NODE_NAME.isNull().and(delivery.PROCESSING_TOKEN.isNotNull())))
            .execute();
        var affected = dslContext.selectDistinct(PUBLICATION_MESSAGE_STATES.DELIVERY_ID)
            .from(PUBLICATION_MESSAGE_STATES)
            .where(PUBLICATION_MESSAGE_STATES.MESSAGE_ID.eq(messageId)).and(PUBLICATION_MESSAGE_STATES.DELETED.isTrue())
            .fetch(PUBLICATION_MESSAGE_STATES.DELIVERY_ID);
        publicationRepublishRepository.revise(affected);
        affected.forEach(publicationMediaRepository::synchronizeForPublication);
    }

    public void reviseForMessage(long messageId, boolean republishChanged) {
        var affected = dslContext.select(coalesce(PUBLICATIONS.REPUBLISH_OWNER_ID, PUBLICATIONS.ID))
            .from(PUBLICATION_MESSAGES)
            .join(PUBLICATIONS).on(PUBLICATIONS.ID.eq(PUBLICATION_MESSAGES.PUBLICATION_ID))
            .where(PUBLICATION_MESSAGES.MESSAGE_ID.eq(messageId))
            .and(republishChanged ? org.jooq.impl.DSL.trueCondition()
                : PUBLICATIONS.REPUBLISH_OWNER_ID.isNull().and(PUBLICATIONS.REPUBLISH_NODE_NAME.isNull()))
            .fetch(0, Long.class);
        publicationRepublishRepository.revise(affected.stream().distinct().toList());
    }

    private Map<Long, List<MessageLinkPreview>> loadPreviews(List<Message> messages) {
        if (messages.isEmpty()) {
            return Map.of();
        }
        Map<Long, List<MessageLinkPreview>> previews = new LinkedHashMap<>();
        dslContext.selectFrom(MESSAGE_LINK_PREVIEWS)
            .where(MESSAGE_LINK_PREVIEWS.MESSAGE_ID.in(messages.stream().map(Message::id).toList()))
            .orderBy(MESSAGE_LINK_PREVIEWS.MESSAGE_ID, MESSAGE_LINK_PREVIEWS.POSITION)
            .forEach(record -> previews.computeIfAbsent(record.getMessageId(), ignored -> new ArrayList<>()).add(
                new MessageLinkPreview(
                    record.getMessageId(),
                    record.getPosition(),
                    record.getSiteName(),
                    record.getUrl(),
                    record.getTitle(),
                    record.getDescription(),
                    jooqMappings.instant(record.getPublishedAt()),
                    record.getImageMediaId()
                )
            ));
        previews.replaceAll((messageId, values) -> List.copyOf(values));
        return Map.copyOf(previews);
    }

    private String requiredMediaHash(String hash) {
        if (hash == null || hash.isBlank()) {
            throw new IllegalStateException("Uploaded publication media has no destination hash");
        }
        return hash;
    }

    private FailureSeries failureSeries(String type, java.time.OffsetDateTime startedAt) {
        return type != null && startedAt != null ? new FailureSeries(type, startedAt.toInstant()) : null;
    }

    private boolean releaseChangedRevision(long publicationId, UUID token, int targetRevision, Instant now) {
        dslContext.update(PUBLICATIONS)
            .setNull(PUBLICATIONS.PROCESSING_TOKEN)
            .setNull(PUBLICATIONS.PROCESSING_UNTIL)
            .set(PUBLICATIONS.UPDATED_AT, jooqMappings.offsetDateTime(now))
            .where(PUBLICATIONS.ID.eq(publicationId))
            .and(PUBLICATIONS.PROCESSING_TOKEN.eq(token))
            .and(PUBLICATIONS.REVISION.ne(targetRevision))
            .execute();
        return false;
    }

    private Map<String, String> destinationStories(long publicationId) {
        return dslContext.select(PUBLICATION_STORIES.FEED_NAME, PUBLICATION_STORIES.STORY_ID)
            .from(PUBLICATION_STORIES)
            .where(PUBLICATION_STORIES.PUBLICATION_ID.eq(publicationId))
            .orderBy(PUBLICATION_STORIES.FEED_NAME)
            .fetchMap(PUBLICATION_STORIES.FEED_NAME, PUBLICATION_STORIES.STORY_ID);
    }

    private boolean complete(
        long publicationId,
        UUID token,
        int targetRevision,
        CreatedPosting created,
        boolean replaceDestinationPostId,
        PublicationDestinationState destinationState
    ) {
        Instant now = clock.instant();
        // A replay can return the original post without applying the retry's body or pin state.
        var needsUpdate = created != null ? PUBLICATIONS.CREATE_REVISION.ne(targetRevision) : falseCondition();
        var update = dslContext.update(PUBLICATIONS)
            .set(
                PUBLICATIONS.PUBLISHED_REVISION,
                when(needsUpdate, PUBLICATIONS.PUBLISHED_REVISION).otherwise(targetRevision)
            )
            .set(
                PUBLICATIONS.DESTINATION_PINNED,
                when(needsUpdate, PUBLICATIONS.DESTINATION_PINNED).otherwise(destinationState.pinned())
            )
            .set(PUBLICATIONS.ATTEMPTS, 0)
            .set(
                PUBLICATIONS.NEXT_ATTEMPT_AT,
                when(PUBLICATIONS.REVISION.ne(targetRevision).or(needsUpdate), jooqMappings.offsetDateTime(now))
            )
            .setNull(PUBLICATIONS.LAST_ERROR)
            .setNull(PUBLICATIONS.FAILURE_TYPE)
            .setNull(PUBLICATIONS.FAILURE_STARTED_AT)
            .setNull(PUBLICATIONS.PROCESSING_TOKEN)
            .setNull(PUBLICATIONS.PROCESSING_UNTIL)
            .set(PUBLICATIONS.UPDATED_AT, jooqMappings.offsetDateTime(now));
        if (replaceDestinationPostId) {
            update.set(PUBLICATIONS.DESTINATION_POST_ID, created != null ? created.postingId() : null)
                .setNull(PUBLICATIONS.LEGACY_PROTECTION_CUTOFF)
                .set(PUBLICATIONS.DESTINATION_CREATED_AT,
                    created != null ? jooqMappings.offsetDateTime(created.createdAt()) : null);
            if (created != null) {
                update.setNull(PUBLICATIONS.CREATE_IDEMPOTENCY_KEY).setNull(PUBLICATIONS.CREATE_REVISION);
            } else {
                update.setNull(PUBLICATIONS.REPUBLISH_REQUESTED_AT)
                    .set(PUBLICATIONS.REPUBLISH_LOOKUP_URIS, new String[0])
                    .set(PUBLICATIONS.REPUBLISH_DELETING, false);
            }
        }
        boolean completed = update.where(PUBLICATIONS.ID.eq(publicationId))
            .and(PUBLICATIONS.PROCESSING_TOKEN.eq(token))
            .execute() == 1;
        if (!completed) {
            return false;
        }
        dslContext.deleteFrom(PUBLICATION_STORIES)
            .where(PUBLICATION_STORIES.PUBLICATION_ID.eq(publicationId))
            .execute();
        destinationState.storyIds().forEach((feedName, storyId) -> dslContext.insertInto(PUBLICATION_STORIES)
            .set(PUBLICATION_STORIES.PUBLICATION_ID, publicationId)
            .set(PUBLICATION_STORIES.FEED_NAME, feedName)
            .set(PUBLICATION_STORIES.STORY_ID, storyId)
            .execute());
        return true;
    }

}
