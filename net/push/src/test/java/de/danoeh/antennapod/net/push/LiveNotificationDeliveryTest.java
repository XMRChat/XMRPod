package de.danoeh.antennapod.net.push;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.ResolveInfo;
import android.service.notification.StatusBarNotification;
import androidx.work.Configuration;
import androidx.work.WorkManager;
import de.danoeh.antennapod.model.feed.Feed;
import de.danoeh.antennapod.net.sync.serviceinterface.SynchronizationQueue;
import de.danoeh.antennapod.net.sync.serviceinterface.SynchronizationQueueStub;
import de.danoeh.antennapod.storage.database.DBWriter;
import de.danoeh.antennapod.storage.database.FeedDatabaseWriter;
import de.danoeh.antennapod.storage.database.PodDBAdapter;
import de.danoeh.antennapod.storage.preferences.UserPreferences;
import de.danoeh.antennapod.ui.notifications.NotificationUtils;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowPackageManager;
import org.unifiedpush.android.connector.data.PublicKeySet;
import org.unifiedpush.android.connector.data.PushEndpoint;
import java.time.Instant;
import java.util.Collections;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class LiveNotificationDeliveryTest {
    @Test
    public void liveChannelVibratesAndReplacesOldChannel() {
        Context context = RuntimeEnvironment.getApplication();
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        manager.createNotificationChannel(new NotificationChannel("live_notifications", "Live streams",
                NotificationManager.IMPORTANCE_DEFAULT));
        NotificationUtils.createChannels(context);
        assertNull(manager.getNotificationChannel("live_notifications"));
        NotificationChannel channel = manager.getNotificationChannel(NotificationUtils.CHANNEL_ID_LIVE_NOTIFICATIONS);
        assertTrue(channel.shouldVibrate());
        assertNotNull(channel.getSound());
        NotificationChannel vibrationOnly = manager.getNotificationChannel(
                NotificationUtils.CHANNEL_ID_LIVE_NOTIFICATIONS_VIBRATE_ONLY);
        assertTrue(vibrationOnly.shouldVibrate());
        assertNull(vibrationOnly.getSound());
    }

    @Test
    public void baselineIsSilentAndPushPollingShareDeduplicationAndRespectDisabledBells() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        UserPreferences.init(context);
        PodDBAdapter.init(context);
        PodDBAdapter.deleteDatabase();
        SynchronizationQueue.setInstance(new SynchronizationQueueStub());
        NotificationUtils.createChannels(context);
        Feed feed = new Feed("https://example.com/feed", null, "Test podcast");
        feed.setItems(Collections.emptyList());
        feed.setState(Feed.STATE_SUBSCRIBED);
        feed = FeedDatabaseWriter.updateFeed(context, feed, false);
        long since = System.currentTimeMillis() - 20_000;
        feed.getPreferences().setLiveNotificationSince(since);
        DBWriter.setFeedPreferences(feed.getPreferences()).get();
        LiveNotifications notifications = LiveNotifications.get(context);
        notifications.getPreferences().edit().clear().commit();
        notifications.initialize(ignored -> "creator");
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);

        JSONArray baseline = snapshot("already-live", since + 1000);
        notifications.checkSnapshot(baseline, null, null);
        notifications.checkSnapshot(baseline, null, null);
        assertEquals(0, manager.getActiveNotifications().length);

        JSONArray next = snapshot("new-broadcast", since + 2000);
        notifications.checkSnapshot(next, "creator", "new-broadcast");
        notifications.checkSnapshot(next, null, null);
        assertEquals(1, manager.getActiveNotifications().length);

        JSONArray later = snapshot("later-broadcast", since + 3000);
        notifications.checkSnapshot(later, "creator", "later-broadcast");
        assertEquals(2, manager.getActiveNotifications().length);
        for (StatusBarNotification posted : manager.getActiveNotifications()) {
            assertEquals(NotificationUtils.CHANNEL_ID_LIVE_NOTIFICATIONS, posted.getNotification().getChannelId());
        }

        feed.getPreferences().setLiveNotificationVibrateOnly(true);
        DBWriter.setFeedPreferences(feed.getPreferences()).get();
        notifications.checkSnapshot(snapshot("quiet-broadcast", since + 3500), "creator", "quiet-broadcast");
        assertEquals(3, manager.getActiveNotifications().length);
        int quiet = 0;
        for (StatusBarNotification posted : manager.getActiveNotifications()) {
            if (NotificationUtils.CHANNEL_ID_LIVE_NOTIFICATIONS_VIBRATE_ONLY.equals(
                    posted.getNotification().getChannelId())) {
                assertNull(posted.getNotification().sound);
                quiet++;
            }
        }
        assertEquals(1, quiet);

        feed.getPreferences().setLiveNotificationSince(0);
        DBWriter.setFeedPreferences(feed.getPreferences()).get();
        notifications.checkSnapshot(snapshot("disabled", since + 4000), "creator", "disabled");
        assertEquals(3, manager.getActiveNotifications().length);
    }

    @Test
    public void setupReminderAndReadinessSurviveTransientFailures() {
        Context context = RuntimeEnvironment.getApplication();
        ensureWorkManager(context);
        LiveNotifications notifications = LiveNotifications.get(context);
        SharedPreferences prefs = notifications.getPreferences();
        prefs.edit().clear().commit();

        assertTrue(notifications.shouldShowSetupReminder());
        assertTrue(notifications.needsSetup());
        assertFalse(notifications.isPushReady());

        String provider = "org.example.push";
        registerFakeDistributor(context, provider);
        prefs.edit()
                .putBoolean("enabled", true)
                .putString("provider", provider)
                .putString("instance", "inst-1")
                .putString("endpoint", "https://push.example/ep1")
                .putString("p256dh", "key1")
                .putString("auth", "auth1")
                .putString("status", "registered")
                .putBoolean("verified", true)
                .putLong("tested_at", 10_000L)
                .commit();

        assertFalse(notifications.shouldShowSetupReminder());
        assertFalse(notifications.needsSetup());
        assertTrue(notifications.isPushReady());

        notifications.unavailable();
        assertEquals("unavailable", prefs.getString("status", ""));
        assertEquals(10_000L, prefs.getLong("tested_at", 0));
        assertFalse(notifications.shouldShowSetupReminder());
        assertFalse(notifications.needsSetup());
        assertFalse(notifications.isPushReady());

        prefs.edit().putString("status", "registered").commit();
        assertTrue(notifications.isPushReady());
        assertEquals(10_000L, prefs.getLong("tested_at", 0));

        notifications.setEnabled(true);
        assertEquals("registered", prefs.getString("status", ""));
        assertEquals(10_000L, prefs.getLong("tested_at", 0));
        assertTrue(notifications.isPushReady());

        notifications.actionRequired();
        assertEquals("action_required", prefs.getString("status", ""));
        assertEquals(10_000L, prefs.getLong("tested_at", 0));
        assertTrue(notifications.needsSetup());
        assertFalse(notifications.isPushReady());
        assertFalse(notifications.shouldShowSetupReminder());

        prefs.edit().putLong("tested_at", 0).putString("status", "registered").remove("verified").commit();
        assertFalse(notifications.shouldShowSetupReminder());
        assertFalse(notifications.needsSetup());

        notifications.setEnabled(false);
        assertEquals("off", prefs.getString("status", ""));
        assertFalse(notifications.shouldShowSetupReminder());
        assertTrue(notifications.needsSetup());

        notifications.unavailable();
        assertEquals("off", prefs.getString("status", ""));
    }

    @Test
    public void endpointRotationAndTestTimeoutPreservePriorTestTimestamp() {
        Context context = RuntimeEnvironment.getApplication();
        ensureWorkManager(context);
        LiveNotifications notifications = LiveNotifications.get(context);
        SharedPreferences prefs = notifications.getPreferences();
        prefs.edit().clear().commit();

        long previousTest = System.currentTimeMillis() - 600_000L;
        prefs.edit()
                .putBoolean("enabled", true)
                .putString("instance", "inst-1")
                .putString("endpoint", "https://push.example/ep1")
                .putString("p256dh", "key1")
                .putString("auth", "auth1")
                .putString("status", "registered")
                .putBoolean("verified", true)
                .putBoolean("automatic_test_queued", true)
                .putLong("tested_at", previousTest)
                .commit();

        notifications.setEndpoint(new PushEndpoint("https://push.example/ep2",
                new PublicKeySet("key2", "auth2"), false));
        assertEquals("https://push.example/ep2", prefs.getString("endpoint", ""));
        assertFalse(prefs.getBoolean("verified", true));
        assertEquals(previousTest, prefs.getLong("tested_at", 0));
        assertTrue(prefs.getBoolean("automatic_test_queued", false));

        long requested = System.currentTimeMillis() - 180_000L;
        prefs.edit().putString("status", "testing").putLong("test_requested_at", requested).commit();
        notifications.checkTestTimeout();
        assertEquals("unavailable", prefs.getString("status", ""));
        assertEquals(previousTest, prefs.getLong("tested_at", 0));

        prefs.edit().putString("status", "testing").putLong("tested_at", requested + 5_000L).commit();
        notifications.checkTestTimeout();
        assertEquals("testing", prefs.getString("status", ""));
    }

    private void ensureWorkManager(Context context) {
        if (!WorkManager.isInitialized()) {
            WorkManager.initialize(context, new Configuration.Builder().build());
        }
    }

    private void registerFakeDistributor(Context context, String packageName) {
        ShadowPackageManager pm = Shadows.shadowOf(context.getPackageManager());
        ResolveInfo info = new ResolveInfo();
        info.activityInfo = new ActivityInfo();
        info.activityInfo.packageName = packageName;
        info.activityInfo.name = packageName + ".Receiver";
        info.activityInfo.exported = true;
        info.activityInfo.enabled = true;
        info.filter = new IntentFilter("org.unifiedpush.android.distributor.REGISTER");
        pm.addResolveInfoForIntent(new Intent("org.unifiedpush.android.distributor.REGISTER"), info);
    }

    private JSONArray snapshot(String session, long started) throws Exception {
        return new JSONArray().put(new JSONObject()
                .put("notificationSessionId", session)
                .put("notificationStartedAt", Instant.ofEpochMilli(started).toString())
                .put("page", new JSONObject().put("path", "creator")));
    }
}
