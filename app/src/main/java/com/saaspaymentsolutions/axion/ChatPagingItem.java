package com.saaspaymentsolutions.axion;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/** A stable message row rendered by Paging 3. */
public final class ChatPagingItem {
    public static final int TYPE_MESSAGE = 0;

    public final int itemType;
    public final String threadId;
    public final int messageOrdinal;
    public final long contentVersion;
    public final @Nullable ChatMessage message;

    private ChatPagingItem(int itemType, String threadId, int messageOrdinal,
                           long contentVersion, @Nullable ChatMessage message) {
        this.itemType = itemType;
        this.threadId = threadId == null ? "" : threadId;
        this.messageOrdinal = messageOrdinal;
        this.contentVersion = contentVersion;
        this.message = message;
    }

    public static ChatPagingItem message(String threadId, int ordinal,
                                         @NonNull ChatMessage message, long contentVersion) {
        return new ChatPagingItem(TYPE_MESSAGE, threadId, ordinal,
                contentVersion, message);
    }

    public String stableKey() {
        return threadId + ":message:" + messageOrdinal;
    }
}
