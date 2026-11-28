package org.moera.importer.application;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.moera.importer.persistence.MessageLinkPreview;
import org.moera.importer.persistence.PublicationContext;
import org.moera.lib.node.types.MediaToAttach;
import org.moera.lib.node.types.body.LinkPreview;

record PublicationPreviews(List<MessageLinkPreview> selected, Set<Long> imageMediaIds) {

    static PublicationPreviews select(List<PublicationContext.Member> members) {
        Map<String, MessageLinkPreview> selected = new LinkedHashMap<>();
        Set<Long> imageMediaIds = new HashSet<>();
        for (var member : members) {
            if (member.message().deleted()) {
                continue;
            }
            for (var preview : member.linkPreviews()) {
                selected.putIfAbsent(preview.url(), preview);
                if (preview.imageMediaId() != null) {
                    imageMediaIds.add(preview.imageMediaId());
                }
            }
        }
        return new PublicationPreviews(List.copyOf(selected.values()), Set.copyOf(imageMediaIds));
    }

    List<LinkPreview> linkPreviews(List<PublicationContext.DeliveredMedia> deliveredMedia) {
        Map<Long, String> hashes = new HashMap<>();
        for (var delivered : deliveredMedia) {
            hashes.put(delivered.media().id(), delivered.destinationMediaHash());
        }
        List<LinkPreview> previews = new ArrayList<>();
        for (var source : selected) {
            LinkPreview preview = new LinkPreview();
            preview.setSiteName(source.siteName());
            preview.setUrl(source.url());
            preview.setTitle(source.title());
            preview.setDescription(source.description());
            if (source.publishedAt() != null) {
                preview.setPublishedAt(source.publishedAt().getEpochSecond());
            }
            preview.setImageHash(hashes.get(source.imageMediaId()));
            previews.add(preview);
        }
        return previews;
    }

    List<MediaToAttach> attachments(List<PublicationContext.DeliveredMedia> deliveredMedia, Set<String> replacedUrls) {
        Set<Long> unusedImages = new HashSet<>(imageMediaIds);
        for (var preview : selected) {
            if (!replacedUrls.contains(preview.url())) {
                unusedImages.remove(preview.imageMediaId());
            }
        }
        List<MediaToAttach> attachments = new ArrayList<>();
        for (var delivered : deliveredMedia) {
            if (!unusedImages.contains(delivered.media().id())) {
                MediaToAttach attachment = new MediaToAttach();
                attachment.setLocalMediaId(delivered.destinationMediaId());
                attachments.add(attachment);
            }
        }
        return attachments;
    }

}
