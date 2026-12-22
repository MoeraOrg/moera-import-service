package org.moera.importer.source.telegram;

import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import it.tdlight.jni.TdApi;
import org.springframework.util.StringUtils;

record TelegramReply(String name, String url, TdApi.FormattedText text) {

    private static final int MAX_EXCERPT_LENGTH = 53;

    static TelegramReply resolve(TdApi.MessageReplyTo replyTo, TelegramForwardMetadataResolver metadataResolver) {
        if (!(replyTo instanceof TdApi.MessageReplyToMessage reply)) {
            return null;
        }
        TdApi.FormattedText quote = reply.quote != null ? reply.quote.text : null;
        boolean hasQuote = quote != null && StringUtils.hasText(quote.text);
        boolean manualQuote = hasQuote && reply.quote.isManual;
        if (!hasQuote) {
            quote = contentText(reply.content);
        }

        long chatId = reply.chatId;
        long messageId = reply.messageId;
        if ((chatId == 0 || messageId <= 0) && reply.origin instanceof TdApi.MessageOriginChannel origin) {
            chatId = origin.chatId;
            messageId = origin.messageId;
        }
        String name = null;
        String url = null;
        if (chatId != 0 && messageId > 0) {
            var target = metadataResolver.replyTarget(chatId, messageId, quote == null);
            if (target != null) {
                name = StringUtils.hasText(target.name()) ? target.name() : null;
                url = TelegramMessageUrl.parse(target.url()).isPresent() ? target.url() : null;
                if (quote == null) {
                    quote = contentText(target.content());
                }
            }
        }
        if (quote != null && !manualQuote) {
            quote = excerpt(quote);
        }
        return name == null && url == null && quote == null ? null : new TelegramReply(name, url, quote);
    }

    private static TdApi.FormattedText contentText(TdApi.MessageContent content) {
        TdApi.FormattedText text = switch (content) {
            case TdApi.MessageText message -> message.text;
            case TdApi.MessageAnimation message -> message.caption;
            case TdApi.MessageAudio message -> message.caption;
            case TdApi.MessageDocument message -> message.caption;
            case TdApi.MessagePhoto message -> message.caption;
            case TdApi.MessageVideo message -> message.caption;
            case TdApi.MessageVoiceNote message -> message.caption;
            case null, default -> null;
        };
        return text != null && StringUtils.hasText(text.text) ? text : null;
    }

    private static TdApi.FormattedText excerpt(TdApi.FormattedText original) {
        var boundaries = BreakIterator.getCharacterInstance(Locale.ROOT);
        boundaries.setText(original.text);
        int end = boundaries.first();
        for (int index = 0; index < MAX_EXCERPT_LENGTH; index++) {
            end = boundaries.next();
            if (end == BreakIterator.DONE) {
                return original;
            }
        }
        if (end == original.text.length()) {
            return original;
        }
        String prefix = original.text.substring(0, end).stripTrailing();
        return new TdApi.FormattedText(prefix + "…", clipEntities(original.entities, prefix.length()));
    }

    private static TdApi.TextEntity[] clipEntities(TdApi.TextEntity[] entities, int end) {
        if (entities == null) {
            return null;
        }
        List<TdApi.TextEntity> clipped = new ArrayList<>();
        for (TdApi.TextEntity entity : entities) {
            if (entity != null && entity.offset >= end) {
                continue;
            }
            if (entity == null || entity.length <= end - entity.offset) {
                clipped.add(entity);
            } else if (canClip(entity.type)) {
                clipped.add(new TdApi.TextEntity(entity.offset, end - entity.offset, entity.type));
            }
        }
        return clipped.toArray(TdApi.TextEntity[]::new);
    }

    private static boolean canClip(TdApi.TextEntityType type) {
        // The formatter derives these link destinations from the visible text.
        return !(type instanceof TdApi.TextEntityTypeUrl
            || type instanceof TdApi.TextEntityTypeMention
            || type instanceof TdApi.TextEntityTypeEmailAddress
            || type instanceof TdApi.TextEntityTypePhoneNumber);
    }

}
