package io.teak.app.test;

import android.content.Intent;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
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
 * A gate called while the identify reply is being handled must not deadlock against it.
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
        assertGateAndReplyBothFinish("{\"reset_push_key\":true}");
    }

    @Test
    public void gateDuringIdentifyReplyWithAdditionalData() throws Exception {
        assertGateAndReplyBothFinish("{\"reset_push_key\":true,\"additional_data\":{\"key\":\"value\"}}");
    }

    private void assertGateAndReplyBothFinish(String usersReply) throws Exception {
        stubFor(post(urlEqualTo("/games/" + TestAppId + "/users.json"))
                .willReturn(aResponse().withStatus(200).withBody(usersReply)));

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
    }

    private static Field field(Class<?> owner, String name) throws Exception {
        final Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
