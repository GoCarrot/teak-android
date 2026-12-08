package io.teak.sdk.io;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.service.notification.StatusBarNotification;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedConstruction;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

import io.teak.sdk.TeakNotification;
import io.teak.sdk.core.DeviceScreenState;

import static org.junit.Assert.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class NotificationRedisplayTest {
    private static final String TAG = "io.teak.sdk.TeakNotification";

    private int originalSdkInt;
    private Context context;
    private final NotificationManager notificationManager = mock(NotificationManager.class);
    private final NotificationChannel channel = mock(NotificationChannel.class);
    private final Notification notification = mock(Notification.class);
    private DefaultAndroidNotification androidNotification;
    // What the OS currently shows, which a blocked notification never reaches
    private final Map<Integer, StatusBarNotification> tray = new HashMap<>();

    @Before
    public void setUp() throws Exception {
        originalSdkInt = Build.VERSION.SDK_INT;
        setSdkInt(Build.VERSION_CODES.TIRAMISU);

        final PackageManager packageManager = mock(PackageManager.class);
        when(packageManager.getLaunchIntentForPackage(anyString())).thenReturn(mock(Intent.class));

        // Not "test_package_name", which would leave DefaultAndroidNotification without a Handler
        context = mock(Context.class);
        when(context.getPackageName()).thenReturn("io.teak.redisplay");
        when(context.getPackageManager()).thenReturn(packageManager);
        when(context.getSystemService(Context.NOTIFICATION_SERVICE)).thenReturn(notificationManager);

        when(notificationManager.areNotificationsEnabled()).thenReturn(true);
        when(notificationManager.getNotificationChannel("teak")).thenReturn(channel);
        setBlocked(false);
        when(notification.getChannelId()).thenReturn("teak");

        doAnswer(invocation -> {
            final int id = invocation.getArgument(1);
            final StatusBarNotification posted = mock(StatusBarNotification.class);
            when(posted.getId()).thenReturn(id);
            when(posted.getTag()).thenReturn(TAG);
            if (channel.getImportance() != NotificationManager.IMPORTANCE_NONE) tray.put(id, posted);
            return null;
        })
            .when(notificationManager)
            .notify(anyString(), anyInt(), any(Notification.class));
        doAnswer(invocation -> tray.remove(invocation.<Integer>getArgument(1))).when(notificationManager).cancel(anyString(), anyInt());
        when(notificationManager.getActiveNotifications()).thenAnswer(invocation -> tray.values().toArray(new StatusBarNotification[0]));

        try (MockedConstruction<Handler> ignored = mockConstruction(Handler.class, (handler, construction) -> {
            when(handler.post(any(Runnable.class))).thenAnswer(invocation -> {
                ((Runnable) invocation.getArgument(0)).run();
                return true;
            });
            when(handler.postDelayed(any(Runnable.class), anyLong())).thenAnswer(invocation -> {
                ((Runnable) invocation.getArgument(0)).run();
                return true;
            });
        })) {
            androidNotification = new DefaultAndroidNotification(context);
        }
    }

    // SDK_INT is a static final, which Field.setInt can't change on a modern JDK. sun.misc.Unsafe
    // isn't on the android.jar compile classpath, so reach it by reflection.
    private static void setSdkInt(int value) throws Exception {
        final Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        final Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        final Object unsafe = theUnsafe.get(null);
        final Field sdkInt = Build.VERSION.class.getField("SDK_INT");
        final Object base = unsafeClass.getMethod("staticFieldBase", Field.class).invoke(unsafe, sdkInt);
        final long offset = (Long) unsafeClass.getMethod("staticFieldOffset", Field.class).invoke(unsafe, sdkInt);
        final Method putInt = unsafeClass.getMethod("putInt", Object.class, long.class, int.class);
        putInt.invoke(unsafe, base, offset, value);
    }

    @After
    public void restoreSdkInt() throws Exception {
        setSdkInt(originalSdkInt);
    }

    private void setBlocked(boolean blocked) {
        when(channel.getImportance()).thenReturn(blocked ? NotificationManager.IMPORTANCE_NONE : NotificationManager.IMPORTANCE_HIGH);
    }

    // Displays an animated notification and returns the id its intents were built with
    private int displayAnimated() {
        final Map<String, Integer> ints = new HashMap<>();
        final Bundle bundle = mock(Bundle.class);
        doAnswer(invocation -> ints.put(invocation.getArgument(0), invocation.getArgument(1))).when(bundle).putInt(anyString(), anyInt());
        when(bundle.getInt(anyString())).thenAnswer(invocation -> ints.getOrDefault(invocation.<String>getArgument(0), 0));
        when(bundle.getString(anyString(), anyString())).thenAnswer(invocation -> invocation.getArgument(1));

        final TeakNotification teakNotification = new TeakNotification(bundle, false);
        teakNotification.isAnimated = true;
        androidNotification.displayNotification(context, teakNotification, notification);
        return teakNotification.platformId;
    }

    private void screenOff() {
        androidNotification.onScreenState(new DeviceScreenState.ScreenStateChangeEvent(
            DeviceScreenState.State.ScreenOff, DeviceScreenState.State.ScreenOn, context));
    }

    private void assertNothingPosted() {
        verify(notificationManager, never()).notify(anyString(), anyInt(), any(Notification.class));
    }

    // A button's intent carries the id from first display, so a tap has to still find the
    // notification after it has been re-posted
    @Test
    public void redisplayKeepsTheIdAndIntents() {
        final PendingIntent contentIntent = mock(PendingIntent.class);
        final PendingIntent deleteIntent = mock(PendingIntent.class);
        notification.contentIntent = contentIntent;
        notification.deleteIntent = deleteIntent;
        final int platformId = displayAnimated();

        screenOff();

        verify(notificationManager, times(2)).notify(eq(TAG), eq(platformId), eq(notification));
        assertSame(contentIntent, notification.contentIntent);
        assertSame(deleteIntent, notification.deleteIntent);

        androidNotification.cancelNotification(platformId, context, null);
        clearInvocations(notificationManager);
        screenOff();
        assertNothingPosted();
    }

    @Test
    public void channelBlockedAfterDisplayIsNotRedisplayed() {
        final int platformId = displayAnimated();
        setBlocked(true);
        clearInvocations(notificationManager);

        screenOff();

        verify(notificationManager).cancel(TAG, platformId);
        assertNothingPosted();

        setBlocked(false);
        screenOff();
        assertNothingPosted();
    }

    // Cleared by the game, or dropped by the OS at display because the channel was blocked
    @Test
    public void notificationThatLeftTheTrayIsNotRedisplayed() {
        displayAnimated();
        tray.clear(); // NotificationManager.cancelAll()
        clearInvocations(notificationManager);

        screenOff();

        assertNothingPosted();
    }

    // Android 6 lists only the group summary, so a missing child says nothing there
    @Test
    public void redisplayDoesNotAskTheTrayOnAndroidSix() throws Exception {
        setSdkInt(Build.VERSION_CODES.M);
        // Before Android 7, NotificationManagerCompat reads these to ask whether notifications are on
        when(context.getApplicationContext()).thenReturn(context);
        when(context.getApplicationInfo()).thenReturn(mock(ApplicationInfo.class));
        final int platformId = displayAnimated();
        tray.clear();
        clearInvocations(notificationManager);

        screenOff();

        verify(notificationManager).notify(eq(TAG), eq(platformId), eq(notification));
    }

    @Test
    public void channelBlockedAfterMovingToTheQuietChannelIsNotRedisplayed() {
        displayAnimated();
        screenOff();
        // What the re-post does to the notification on a device
        when(notification.getChannelId()).thenReturn("teak-no-sound-or-vibrate");
        setBlocked(true);
        clearInvocations(notificationManager);

        screenOff();

        assertNothingPosted();
    }
}
