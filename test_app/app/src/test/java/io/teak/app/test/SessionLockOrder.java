package io.teak.app.test;

import android.content.Intent;

import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import io.teak.sdk.Request;
import io.teak.sdk.Teak;
import io.teak.sdk.TeakConfiguration;
import io.teak.sdk.TeakEvent;
import io.teak.sdk.configuration.AppConfiguration;
import io.teak.sdk.configuration.DeviceConfiguration;
import io.teak.sdk.configuration.RemoteConfiguration;
import io.teak.sdk.core.InstrumentableReentrantLock;
import io.teak.sdk.core.Session;
import io.teak.sdk.event.LifecycleEvent;
import io.teak.sdk.event.RemoteConfigurationEvent;
import io.teak.sdk.event.UserIdEvent;
import io.teak.sdk.push.IPushProvider;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * A gate called while the identify reply is being handled, or from a subscriber receiving the events
 * held for identify, must not deadlock.
 */
public class SessionLockOrder extends TeakHttpUnitTest {
    private final CountDownLatch insideReply = new CountDownLatch(1);
    private final CountDownLatch finishReply = new CountDownLatch(1);
    private RemoteConfiguration originalRemoteConfiguration;
    private boolean originalInterruptLongLocks;

    @Before
    public void startFromNoSession() throws Exception {
        // Block on contended locks as a release build does, rather than throwing
        originalInterruptLongLocks = InstrumentableReentrantLock.interruptLongLocksAndReport;
        InstrumentableReentrantLock.interruptLongLocksAndReport = false;

        resetSessionStatics();
        Request.setTeakApiKey("test_teak_api_key");
        originalRemoteConfiguration = (RemoteConfiguration) field(Request.class, "remoteConfiguration").get(null);

        final Method register = Session.class.getDeclaredMethod("registerStaticEventListeners");
        register.setAccessible(true);
        register.invoke(null);

        // reset_push_key in the reply calls the push provider from inside the reply callback
        final IPushProvider parkTheReply = () -> {
            insideReply.countDown();
            try {
                finishReply.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
        };
        field(DeviceConfiguration.class, "pushProvider").set(TeakConfiguration.get().deviceConfiguration, parkTheReply);
    }

    @After
    public void restoreStatics() throws Exception {
        finishReply.countDown();
        field(Request.class, "remoteConfiguration").set(null, originalRemoteConfiguration);
        resetSessionStatics();
        InstrumentableReentrantLock.interruptLongLocksAndReport = originalInterruptLongLocks;
    }

    @Test
    public void gateDuringIdentifyReply() throws Exception {
        stubFor(post(urlEqualTo("/games/" + TestAppId + "/users.json"))
                .willReturn(aResponse().withStatus(200).withBody("{\"reset_push_key\":true}")));

        final RemoteConfiguration remoteConfiguration = mockRemoteConfiguration();
        field(Request.class, "remoteConfiguration").set(null, remoteConfiguration);

        TeakEvent.postEvent(new UserIdEvent("session_lock_order", new Teak.UserConfiguration()));
        TeakEvent.postEvent(new LifecycleEvent(LifecycleEvent.Resumed, mock(Intent.class), context));
        TeakEvent.postEvent(new RemoteConfigurationEvent(remoteConfiguration));

        assertTrue("The identify reply was never handled", insideReply.await(5, TimeUnit.SECONDS));

        final Session session = (Session) field(Session.class, "currentSession").get(null);
        final ReentrantLock currentSessionLock = (ReentrantLock) field(Session.class, "currentSessionLock").get(null);
        final ReentrantLock stateLock = (ReentrantLock) field(Session.class, "stateLock").get(session);

        final CountDownLatch gateRan = new CountDownLatch(1);
        final Thread gate = new Thread(() -> Session.whenUserIdIsReadyRun(ignored -> gateRan.countDown()), "gate");
        gate.setDaemon(true);
        gate.start();

        final long deadline = System.currentTimeMillis() + 5000;
        while (!currentSessionLock.hasQueuedThread(gate) && !stateLock.hasQueuedThread(gate)) {
            assertTrue("The gate never waited on the reply", System.currentTimeMillis() < deadline);
            Thread.sleep(5);
        }

        finishReply.countDown();

        gate.join(5000);
        assertFalse("Deadlock: the gate and the identify reply are waiting on each other", gate.isAlive());
        assertTrue("The gated work never ran", gateRan.await(5, TimeUnit.SECONDS));
        assertEquals(Session.State.UserIdentified, field(Session.class, "state").get(session));
    }

    public static class HeldEvent {}

    public static class GateCallingSubscriber {
        final CountDownLatch received = new CountDownLatch(1);
        final CountDownLatch callGate = new CountDownLatch(1);
        final CountDownLatch gateReturned = new CountDownLatch(1);

        @Subscribe
        public void onHeldEvent(HeldEvent event) throws InterruptedException {
            received.countDown();
            callGate.await(10, TimeUnit.SECONDS);
            Session.whenUserIdIsReadyRun(ignored -> {});
            gateReturned.countDown();
        }
    }

    @Test
    public void gateFromSubscriberDuringHeldEventDelivery() throws Exception {
        @SuppressWarnings("unchecked")
        final List<Object> heldEvents = (List<Object>) field(Session.class, "userIdReadyEventBusQueue").get(null);
        final ReentrantLock heldEventsLock = (ReentrantLock) field(Session.class, "userIdReadyEventBusQueueLock").get(null);
        final Method deliver = Session.class.getDeclaredMethod("postQueuedUserIdReadyEvents");
        deliver.setAccessible(true);

        final GateCallingSubscriber subscriber = new GateCallingSubscriber();
        EventBus.getDefault().register(subscriber);
        try {
            // With no session, a post is held
            Session.whenUserIdIsReadyPost(new HeldEvent());

            final Thread delivery = new Thread(() -> {
                try {
                    deliver.invoke(null);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }, "delivery");
            delivery.setDaemon(true);
            delivery.start();
            assertTrue("The held event was never delivered", subscriber.received.await(5, TimeUnit.SECONDS));

            final Object postedDuringDelivery = new Object();
            final Thread poster = new Thread(() -> Session.whenUserIdIsReadyPost(postedDuringDelivery), "poster");
            poster.setDaemon(true);
            poster.start();

            // The post either completes or waits on the delivery while holding currentSessionLock
            final long deadline = System.currentTimeMillis() + 5000;
            while (poster.isAlive() && !heldEventsLock.hasQueuedThread(poster)) {
                assertTrue("The post neither finished nor waited", System.currentTimeMillis() < deadline);
                Thread.sleep(5);
            }

            subscriber.callGate.countDown();

            delivery.join(5000);
            assertFalse("Deadlock: the subscriber's gate and a post are waiting on each other", delivery.isAlive());
            poster.join(5000);
            assertFalse("The post never returned", poster.isAlive());
            assertTrue("The subscriber's gate never returned", subscriber.gateReturned.await(0, TimeUnit.SECONDS));
            assertEquals(Collections.singletonList(postedDuringDelivery), heldEvents);
        } finally {
            subscriber.callGate.countDown();
            EventBus.getDefault().unregister(subscriber);
        }
    }

    private static RemoteConfiguration mockRemoteConfiguration() {
        // A heartbeat interval of 0 sends no heartbeats
        return new RemoteConfiguration(mock(AppConfiguration.class),
            "127.0.0.1",
            null,
            null,
            "mock_gcm_sender_id",
            "mock_firebase_app_id",
            false,
            false,
            null,
            null,
            0,
            new ArrayList<Teak.Channel.Category>(),
            true);
    }

    private static void resetSessionStatics() throws Exception {
        field(Session.class, "currentSession").set(null, null);
        field(Session.class, "pendingUserId").set(null, null);
        field(Session.class, "pendingEmail").set(null, null);
        field(Session.class, "pendingFacebookId").set(null, null);
        ((List<?>) field(Session.class, "userIdReadyEventBusQueue").get(null)).clear();
        ((List<?>) field(Session.class, "userIdReadyRunnableQueue").get(null)).clear();
    }

    private static Field field(Class<?> owner, String name) throws Exception {
        final Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
