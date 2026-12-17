package io.customer.messaginginapp.inbox;

import java.util.List;

import kotlin.Unit;

/**
 * Uses the inbox count API the way a Java app would. Compiling this proves the API is usable from
 * Java; {@code NotificationInboxCountsTest} also runs it.
 */
public final class NotificationInboxJavaCaller {
    private NotificationInboxJavaCaller() {
    }

    public static NotificationInboxUnopenedCountListener run(NotificationInbox inbox, List<String> results) {
        inbox.fetchTotalCount(count -> {
            results.add("total=" + count);
            return Unit.INSTANCE;
        });
        inbox.fetchTotalCount("news", count -> {
            results.add("totalNews=" + count);
            return Unit.INSTANCE;
        });
        inbox.fetchUnopenedCount(count -> {
            results.add("unopened=" + count);
            return Unit.INSTANCE;
        });
        inbox.fetchUnopenedCount(null, count -> {
            results.add("unopenedNullTopic=" + count);
            return Unit.INSTANCE;
        });

        NotificationInboxUnopenedCountListener listener = count -> results.add("listener=" + count);
        inbox.addUnopenedCountListener(listener);
        inbox.addUnopenedCountListener(listener, "news");

        inbox.markAllMessagesOpened("news");
        inbox.markAllMessagesOpened();
        return listener;
    }

    public static void remove(NotificationInbox inbox, NotificationInboxUnopenedCountListener listener) {
        inbox.removeUnopenedCountListener(listener);
    }
}
