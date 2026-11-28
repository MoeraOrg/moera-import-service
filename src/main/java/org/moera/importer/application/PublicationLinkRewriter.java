package org.moera.importer.application;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import jakarta.inject.Inject;

import org.moera.importer.model.Destination;
import org.moera.importer.moera.MoeraService;
import org.moera.importer.persistence.PublicationContext;
import org.moera.importer.persistence.PublicationLinkRepository;
import org.moera.importer.persistence.PublicationLinkRepository.PostingTarget;
import org.moera.importer.source.telegram.TelegramMessageUrl;
import org.moera.lib.UniversalLocation;
import org.moera.lib.node.types.MediaToAttach;
import org.moera.lib.node.types.SourceFormat;
import org.moera.lib.node.types.body.Body;
import org.moera.lib.node.types.body.LinkPreview;
import org.springframework.stereotype.Component;

@Component
public class PublicationLinkRewriter {

    @Inject
    private PublicationLinkRepository publicationLinkRepository;

    @Inject
    private MoeraService moeraService;

    public PublicationPayload rewrite(PublicationPayload payload, PublicationContext context) {
        Map<TelegramMessageUrl, String> replacements = findReplacements(
            payload.bodySrc(), payload.bodySrcFormat(), context.destination()
        );
        if (replacements.isEmpty() && payload.bodySrc().getLinkPreviews().isEmpty()) {
            return payload;
        }
        Body body = payload.bodySrc().clone();
        body.setText(TelegramLinkRewriter.rewrite(body.getText(), payload.bodySrcFormat(), replacements));
        Set<String> replacedImageUrls = new HashSet<>();
        List<LinkPreview> previews = new ArrayList<>();
        for (LinkPreview source : body.getLinkPreviews()) {
            String url = TelegramLinkRewriter.rewriteUrl(source.getUrl(), replacements);
            LinkPreview postingPreview = moeraService.getPostingPreview(url);
            if (postingPreview != null) {
                previews.add(postingPreview);
                if (source.getImageHash() != null) {
                    replacedImageUrls.add(source.getUrl());
                }
            } else {
                source.setUrl(url);
                previews.add(source);
            }
        }
        body.setLinkPreviews(previews);
        List<MediaToAttach> media = replacedImageUrls.isEmpty() ? payload.media()
            : PublicationPreviews.select(context.members()).attachments(context.media(), replacedImageUrls);
        return new PublicationPayload(
            body, payload.bodySrcFormat(), media, payload.publications(), payload.pinned(), payload.externalSourceUri()
        );
    }

    private Map<TelegramMessageUrl, String> findReplacements(Body body, SourceFormat format, Destination destination) {
        Set<TelegramMessageUrl> urls = new HashSet<>(TelegramLinkRewriter.collect(body.getText(), format));
        for (var preview : body.getLinkPreviews()) {
            TelegramMessageUrl.parse(preview.getUrl()).ifPresent(urls::add);
        }
        if (urls.isEmpty()) {
            return Map.of();
        }
        Map<TelegramMessageUrl, String> replacements = new HashMap<>();
        publicationLinkRepository.findTargets(urls).forEach((url, targets) -> {
            PostingTarget target = selectTarget(targets, destination.id());
            if (target != null) {
                replacements.put(url, UniversalLocation.redirectTo(
                    target.nodeName(), null, "/post/" + target.postingId(), null, null
                ));
            }
        });
        return replacements;
    }

    private PostingTarget selectTarget(List<PostingTarget> targets, long destinationId) {
        if (targets.stream().map(PostingTarget::messageId).distinct().count() != 1) {
            return null;
        }
        List<PostingTarget> local = targets.stream().filter(target -> target.destinationId() == destinationId).toList();
        List<PostingTarget> candidates = local.isEmpty() ? targets : local;
        return candidates.size() == 1 ? candidates.getFirst() : null;
    }

}
