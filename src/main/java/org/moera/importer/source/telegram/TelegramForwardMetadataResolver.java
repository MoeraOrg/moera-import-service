package org.moera.importer.source.telegram;

import it.tdlight.jni.TdApi;
import org.springframework.util.StringUtils;

public interface TelegramForwardMetadataResolver {

    TelegramForwardMetadataResolver EMPTY = new TelegramForwardMetadataResolver() {

        @Override
        public Source user(long userId) {
            return null;
        }

        @Override
        public Source chat(long chatId) {
            return null;
        }

    };

    Source user(long userId);

    Source chat(long chatId);

    default String messageLink(long chatId, long messageId) {
        return publicMessageLink(chat(chatId), messageId, false);
    }

    default ReplyTarget replyTarget(long chatId, long messageId, boolean needsContent) {
        Source source = chat(chatId);
        return source == null ? null : new ReplyTarget(source.name(), publicMessageLink(source, messageId, true), null);
    }

    static String publicMessageLink(Source source, long messageId, boolean singleMessage) {
        long publicMessageId = messageId >> 20;
        if (source == null || !StringUtils.hasText(source.username()) || publicMessageId <= 0) {
            return null;
        }
        return "https://t.me/" + source.username() + "/" + publicMessageId + (singleMessage ? "?single" : "");
    }

    record Source(String name, String username) {
    }

    record ReplyTarget(String name, String url, TdApi.MessageContent content) {
    }

}
