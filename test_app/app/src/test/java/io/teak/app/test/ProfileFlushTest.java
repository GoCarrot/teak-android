package io.teak.app.test;

import com.github.tomakehurst.wiremock.verification.LoggedRequest;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.function.BooleanSupplier;

import io.teak.sdk.Request;
import io.teak.sdk.Teak;
import io.teak.sdk.TeakConfiguration;
import io.teak.sdk.TeakInstance;
import io.teak.sdk.configuration.AppConfiguration;
import io.teak.sdk.configuration.RemoteConfiguration;
import io.teak.sdk.core.InstrumentableReentrantLock;
import io.teak.sdk.core.Session;
import io.teak.sdk.core.TeakCore;
import io.teak.sdk.core.UserProfile;
import io.teak.sdk.json.JSONObject;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.findAll;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;

/**
 * Player properties set around the session going to Expiring, from the public setters down to the
 * /me/profile wire body.
 */
public class ProfileFlushTest extends TeakHttpUnitTest {
    // Long enough that a send during a test can only be a flush or an immediate send
    private static final int BATCH_SECONDS = 600;
    private static final String USERS_PATH = "/games/" + TestAppId + "/users.json";
    private static final String PROFILE_JSON = "{\"context\":\"c\","
                                               + "\"string_attributes\":{\"tier\":null,\"title\":null},\"number_attributes\":{}}";

    private RemoteConfiguration originalRemoteConfiguration;
    private TeakInstance originalInstance;
    private Object originalCurrentSession;
    private final List<CountDownLatch> latches = new ArrayList<>();

    @Before
    public void setUp() throws Exception {
        // Setters and the operation queue take the session locks while the test thread changes state
        InstrumentableReentrantLock.interruptLongLocksAndReport = false;

        Request.setTeakApiKey("test_teak_api_key");
        originalRemoteConfiguration = (RemoteConfiguration) get(Request.class, "remoteConfiguration", null);
        useBatchTime(BATCH_SECONDS);

        originalInstance = Teak.Instance;
        // The setters read no instance state
        Teak.Instance = mock(TeakInstance.class, CALLS_REAL_METHODS);

        originalCurrentSession = get(Session.class, "currentSession", null);
        set(Session.class, "currentSession", null, null);
        heldRunnables().clear();

        // Requests still queued from earlier test classes can arrive during these tests
        stubFor(any(anyUrl()).atPriority(10).willReturn(aResponse().withStatus(200).withBody("{}")));
        stubFor(post(urlEqualTo("/me/profile")).willReturn(aResponse().withStatus(200).withBody("{}")));
    }

    @After
    public void tearDown() throws Exception {
        for (CountDownLatch latch : latches) {
            latch.countDown();
        }
        operationQueue().submit(() -> {}).get(5, TimeUnit.SECONDS);
        heldRunnables().clear();
        set(Session.class, "currentSession", null, originalCurrentSession);
        Teak.Instance = originalInstance;
        set(Request.class, "remoteConfiguration", null, originalRemoteConfiguration);
    }

    @Test
    public void propertySetJustBeforeExpiringIsInTheFlush() throws Exception {
        final Session session = identifiedSession();
        // Held until teardown: the send has to go out without this queue
        hold((ExecutorService) get(Session.class, "executionQueue", session));

        Teak.setStringAttribute("tier", "gold");
        // The public setter returns before the write has moved on
        profileQueue().submit(() -> {}).get(5, TimeUnit.SECONDS);
        setState(session, Session.State.Expiring);

        assertEquals("gold", stringAttribute(awaitSends(1).get(0), "tier"));
    }

    @Test
    public void propertyStillOnItsWayAtExpiringIsInTheFlush() throws Exception {
        final Session session = identifiedSession();
        Teak.setStringAttribute("tier", "gold");
        settle();

        final CountDownLatch release = hold(profileQueue());
        Teak.setStringAttribute("title", "captain");
        setState(session, Session.State.Expiring);
        release.countDown();
        settle();

        final List<LoggedRequest> sends = sends();
        assertEquals(1, sends.size());
        assertEquals("gold", stringAttribute(sends.get(0), "tier"));
        assertEquals("captain", stringAttribute(sends.get(0), "title"));
    }

    @Test
    public void propertySetAsTheSessionEndsIsSentRightAway() throws Exception {
        final Session session = identifiedSession();
        setState(session, Session.State.Expiring);

        Teak.setStringAttribute("tier", "gold");
        assertEquals("gold", stringAttribute(awaitSends(1).get(0), "tier"));

        // Set while Expiring, but the session is Expired by the time the write is applied
        final CountDownLatch release = hold(operationQueue());
        Teak.setStringAttribute("tier", "platinum");
        profileQueue().submit(() -> {}).get(5, TimeUnit.SECONDS);
        setState(session, Session.State.Expired);
        release.countDown();

        assertEquals("platinum", stringAttribute(awaitSends(2).get(1), "tier"));
    }

    // No transition to UserIdentified happens when the users.json reply lands while Expiring
    @Test
    public void propertyHeldForIdentifyIsSentWhenTheReplyLandsWhileExpiring() throws Exception {
        stubFor(post(urlEqualTo(USERS_PATH)).willReturn(aResponse().withStatus(200).withFixedDelay(1000).withBody("{\"user_profile\":" + PROFILE_JSON + "}")));
        final Session session = newSession();
        set(Session.class, "userId", session, "profile_flush_user");
        set(Session.class, "currentSession", null, session);
        setState(session, Session.State.Configured);
        await("users.json request", () -> !findAll(postRequestedFor(urlEqualTo(USERS_PATH)).withRequestBody(containing("profile_flush_user"))).isEmpty());

        Teak.setStringAttribute("tier", "older");
        await("held write", () -> heldCount() == 1);
        setState(session, Session.State.Expiring);
        await("identify reply", () -> read(Session.class, "userProfile", session) != null && read(Session.class, "previousState", session) == Session.State.UserIdentified);

        assertEquals("older", stringAttribute(awaitSends(1).get(0), "tier"));

        Teak.setStringAttribute("tier", "newer");
        awaitSends(2);
        settle();

        // Back to the foreground and away again
        setState(session, Session.State.UserIdentified);
        settle((ExecutorService) get(Session.class, "executionQueue", session));
        setState(session, Session.State.Expiring);
        settle();

        final List<LoggedRequest> sends = sends();
        assertEquals("newer", stringAttribute(sends.get(sends.size() - 1), "tier"));
    }

    @Test
    public void heldPropertyDoesNotOvertakeANewerOneAfterIdentify() throws Exception {
        final Session session = newSession();
        set(Session.class, "userId", session, "profile_flush_user");
        set(Session.class, "userProfile", session, newProfile(session));
        set(Session.class, "state", session, Session.State.IdentifyingUser);
        set(Session.class, "currentSession", null, session);

        Teak.setStringAttribute("tier", "older");
        await("held write", () -> heldCount() == 1);

        final ExecutorService executionQueue = (ExecutorService) get(Session.class, "executionQueue", session);
        final CountDownLatch release = hold(executionQueue);
        setState(session, Session.State.UserIdentified);
        Teak.setStringAttribute("tier", "newer");
        profileQueue().submit(() -> {}).get(5, TimeUnit.SECONDS);
        setState(session, Session.State.Expiring);

        assertEquals("newer", stringAttribute(awaitSends(1).get(0), "tier"));
        release.countDown();
        settle(executionQueue);

        final List<LoggedRequest> sends = sends();
        assertEquals("newer", stringAttribute(sends.get(sends.size() - 1), "tier"));
    }

    @Test
    public void propertySetDuringASendReportsItsOwnAge() throws Exception {
        useBatchTime(0);
        stubFor(post(urlEqualTo("/me/profile")).willReturn(aResponse().withStatus(200).withFixedDelay(500).withBody("{}")));
        identifiedSession();

        Teak.setStringAttribute("tier", "gold");
        awaitSends(1);
        Teak.setStringAttribute("tier", "platinum");

        final long age = new JSONObject(awaitSends(2).get(1).getBodyAsString()).getLong("ms_since_first_event");
        assertTrue("ms_since_first_event was " + age, age >= 0 && age < 10000);
    }

    // identifyUser can hold the state lock for seconds, and the flush waits behind this queue
    @Test
    public void applyingAPropertyDoesNotWaitForTheStateLock() throws Exception {
        final Session session = identifiedSession();
        final UserProfile profile = (UserProfile) get(Session.class, "userProfile", session);
        final Lock stateLock = (Lock) get(Session.class, "stateLock", session);

        stateLock.lock();
        try {
            profile.setStringAttribute("tier", "gold");
            operationQueue().submit(() -> {}).get(2, TimeUnit.SECONDS);
        } finally {
            stateLock.unlock();
        }
    }

    ///// Session

    private static Session newSession() throws Exception {
        final Constructor<Session> constructor = Session.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        final Session session = constructor.newInstance();
        // Set after construction, which would otherwise move straight on to Configured. No
        // heartbeat, so returning to UserIdentified doesn't ping the real server.
        TeakConfiguration.get().remoteConfiguration = (RemoteConfiguration) get(Request.class, "remoteConfiguration", null);
        return session;
    }

    private static Session identifiedSession() throws Exception {
        final Session session = newSession();
        set(Session.class, "userId", session, "profile_flush_user");
        set(Session.class, "userProfile", session, newProfile(session));
        set(Session.class, "state", session, Session.State.UserIdentified);
        set(Session.class, "currentSession", null, session);
        return session;
    }

    private static UserProfile newProfile(Session session) throws Exception {
        final Constructor<UserProfile> constructor = UserProfile.class.getDeclaredConstructor(Session.class, Map.class);
        constructor.setAccessible(true);
        return constructor.newInstance(session, new JSONObject(PROFILE_JSON).toMap());
    }

    private static void setState(Session session, Session.State state) throws Exception {
        final Method method = Session.class.getDeclaredMethod("setState", Session.State.class);
        method.setAccessible(true);
        assertTrue("Could not move to " + state, (Boolean) method.invoke(session, state));
    }

    private static void useBatchTime(int seconds) throws Exception {
        final JSONObject endpoints = new JSONObject("{\"127.0.0.1\":{\"/me/profile\":{\"batch\":{\"time\":" + seconds + "}}},"
                                                    + "\"gocarrot.com\":{\"/session_resume\":{\"blackhole\":true}}}");
        set(Request.class, "remoteConfiguration", null,
            new RemoteConfiguration(mock(AppConfiguration.class), "127.0.0.1", null, null,
                "mock_gcm_sender_id", "mock_firebase_app_id", false, false, endpoints, null,
                0, new ArrayList<Teak.Channel.Category>(), true));
    }

    ///// Queues

    private static ExecutorService operationQueue() throws Exception {
        return (ExecutorService) get(TeakCore.class, "operationQueue", null);
    }

    private static ExecutorService profileQueue() throws Exception {
        return (ExecutorService) get(Session.class, "profileQueue", null);
    }

    private CountDownLatch hold(ExecutorService queue) {
        final CountDownLatch release = new CountDownLatch(1);
        latches.add(release);
        queue.execute(() -> {
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
        });
        return release;
    }

    // Waits out everything a setter or flush has queued, including a send with no delay
    private static void settle(ExecutorService... first) throws Exception {
        for (ExecutorService queue : first) {
            queue.submit(() -> {}).get(5, TimeUnit.SECONDS);
        }
        profileQueue().submit(() -> {}).get(5, TimeUnit.SECONDS);
        operationQueue().submit(() -> {}).get(5, TimeUnit.SECONDS);
        operationQueue().submit(() -> {}).get(5, TimeUnit.SECONDS);
    }

    @SuppressWarnings("unchecked")
    private static List<Object> heldRunnables() throws Exception {
        return (List<Object>) get(Session.class, "userIdReadyRunnableQueue", null);
    }

    private static int heldCount() {
        try {
            return heldRunnables().size();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    ///// Wire

    private static List<LoggedRequest> sends() {
        return findAll(postRequestedFor(urlEqualTo("/me/profile")));
    }

    private static List<LoggedRequest> awaitSends(int count) throws Exception {
        await(count + " /me/profile sends", () -> sends().size() >= count);
        return sends();
    }

    private static String stringAttribute(LoggedRequest request, String key) {
        return new JSONObject(request.getBodyAsString()).getJSONObject("string_attributes").optString(key, null);
    }

    private static void await(String what, BooleanSupplier condition) throws Exception {
        final long deadline = System.currentTimeMillis() + 5000;
        while (!condition.getAsBoolean()) {
            assertTrue("Timed out waiting for " + what, System.currentTimeMillis() < deadline);
            Thread.sleep(25);
        }
    }

    ///// Reflection

    private static Field field(Class<?> cls, String name) throws Exception {
        final Field f = cls.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static Object get(Class<?> cls, String name, Object target) throws Exception {
        return field(cls, name).get(target);
    }

    private static Object read(Class<?> cls, String name, Object target) {
        try {
            return get(cls, name, target);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static void set(Class<?> cls, String name, Object target, Object value) throws Exception {
        field(cls, name).set(target, value);
    }
}
