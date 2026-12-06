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
    private static final String REPLY_COUNTRY = "ZZ";
    private static final String PROFILE_REPLY = "{\"country_code\":\"" + REPLY_COUNTRY + "\",\"user_profile\":" + PROFILE_JSON + "}";
    private static final String NO_PROFILE_REPLY = "{\"country_code\":\"" + REPLY_COUNTRY + "\"}";

    private RemoteConfiguration originalRemoteConfiguration;
    private TeakInstance originalInstance;
    private Object originalCurrentSession;
    private final List<CountDownLatch> latches = new ArrayList<>();

    @Before
    public void setUp() throws Exception {
        // The operation queue takes the session locks while the test thread changes state
        InstrumentableReentrantLock.interruptLongLocksAndReport = false;

        Request.setTeakApiKey("test_teak_api_key");
        originalRemoteConfiguration = (RemoteConfiguration) get(Request.class, "remoteConfiguration", null);
        useBatchTime(BATCH_SECONDS);

        originalInstance = Teak.Instance;
        // The setters read no instance state
        Teak.Instance = mock(TeakInstance.class, CALLS_REAL_METHODS);

        originalCurrentSession = get(Session.class, "currentSession", null);
        set(Session.class, "currentSession", null, null);
        resetProfileWrites();

        stubFor(post(urlEqualTo("/me/profile")).willReturn(aResponse().withStatus(200).withBody("{}")));
    }

    @After
    public void tearDown() throws Exception {
        for (CountDownLatch latch : latches) {
            latch.countDown();
        }
        operationQueue().submit(() -> {}).get(5, TimeUnit.SECONDS);
        resetProfileWrites();
        set(Session.class, "currentSession", null, originalCurrentSession);
        Teak.Instance = originalInstance;
        set(Request.class, "remoteConfiguration", null, originalRemoteConfiguration);
    }

    @Test
    public void propertySetJustBeforeExpiringIsInTheFlush() throws Exception {
        final Session session = identifiedSession();
        // Held until teardown: nothing about the write may wait on this queue
        hold((ExecutorService) get(Session.class, "executionQueue", session));

        Teak.setStringAttribute("tier", "gold");
        setState(session, Session.State.Expiring);

        assertEquals("gold", stringAttribute(awaitSends(1).get(0), "tier"));
    }

    @Test
    public void propertyStillOnItsWayAtExpiringIsInTheFlush() throws Exception {
        final Session session = identifiedSession();
        Teak.setStringAttribute("tier", "gold");
        settle();

        final CountDownLatch release = hold(operationQueue());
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
    }

    @Test
    public void propertySetBackInTheForegroundWaitsForTheBatchTimer() throws Exception {
        final Session session = identifiedSession();
        setState(session, Session.State.Expiring);
        setState(session, Session.State.UserIdentified);

        Teak.setStringAttribute("tier", "gold");
        settle();

        assertEquals(0, sends().size());
    }

    // A remote config update while in the background sends the session back to Configured, to identify again
    @Test
    public void propertySetBackInTheForegroundBeforeIdentifyingAgainWaitsForTheBatchTimer() throws Exception {
        final Session session = identifiedSession();
        setState(session, Session.State.Expiring);
        // Keeps the Configured transition from starting an identify
        set(Session.class, "userId", session, null);
        setState(session, Session.State.Configured);

        Teak.setStringAttribute("tier", "gold");
        settle();

        assertEquals(0, sends().size());
    }

    @Test
    public void propertySetAfterTheSessionExpiredWaitsForTheNextPlayer() throws Exception {
        final Session session = identifiedSession();
        setState(session, Session.State.Expiring);
        setState(session, Session.State.Expired);
        settle();
        final int flushes = sends().size();

        Teak.setStringAttribute("tier", "gold");
        settle();

        assertEquals(1, heldCount());
        assertEquals(flushes, sends().size());
    }

    // The queue can be busy long enough for the session to be replaced before the write runs
    @Test
    public void propertyGoesToThePlayerItWasSetForWhenTheSessionIsReplacedBeforeItRuns() throws Exception {
        identifiedSession();

        final CountDownLatch release = hold(operationQueue());
        Teak.setStringAttribute("tier", "gold");
        logout();
        release.countDown();
        settle();

        assertEquals("gold", stringAttribute(awaitSends(1).get(0), "tier"));
        assertEquals(0, heldCount());
    }

    @Test
    public void propertyHeldForIdentifyIsAppliedWhenTheReplyLands() throws Exception {
        final Session session = sessionIdentifyingWithAHeldProperty("older", PROFILE_REPLY);
        awaitReply(session);
        settle();
        assertEquals(0, heldCount());

        setState(session, Session.State.Expiring);
        assertEquals("older", stringAttribute(awaitSends(1).get(0), "tier"));
    }

    @Test
    public void propertyHeldForIdentifyIsSentWhenTheReplyLandsWhileExpiring() throws Exception {
        final Session session = sessionIdentifyingWithAHeldProperty("older", PROFILE_REPLY);
        setState(session, Session.State.Expiring);
        awaitReply(session);

        assertEquals("older", stringAttribute(awaitSends(1).get(0), "tier"));
    }

    // The newer write is already waiting on operationQueue when the reply lands
    @Test
    public void heldPropertyDoesNotOvertakeANewerOneWhenTheReplyLands() throws Exception {
        final Session session = sessionIdentifyingWithAHeldProperty("older", PROFILE_REPLY);
        setState(session, Session.State.Expiring);

        final CountDownLatch release = hold(operationQueue());
        Teak.setStringAttribute("tier", "newer");
        awaitReply(session);
        release.countDown();
        settle();

        final List<LoggedRequest> sends = sends();
        assertEquals("newer", stringAttribute(sends.get(sends.size() - 1), "tier"));
    }

    @Test
    public void heldPropertyIsDroppedWhenTheReplyHasNoProfile() throws Exception {
        final Session session = sessionIdentifyingWithAHeldProperty("older", NO_PROFILE_REPLY);
        awaitReply(session);
        settle();

        assertEquals(0, heldCount());
    }

    // The game logged out while identify was in flight; the write is for the next player
    @Test
    public void lateReplyForALoggedOutSessionLeavesTheNextPlayersPropertyHeld() throws Exception {
        final Session session = sessionIdentifyingWithAHeldProperty("next player", PROFILE_REPLY);
        logout();
        awaitReply(session);
        settle();

        assertEquals(1, heldCount());
        assertEquals(0, sends().size());
    }

    @Test
    public void lateReplyWithNoProfileForALoggedOutSessionLeavesTheNextPlayersPropertyHeld() throws Exception {
        final Session session = sessionIdentifyingWithAHeldProperty("next player", NO_PROFILE_REPLY);
        logout();
        awaitReply(session);
        settle();

        assertEquals(1, heldCount());
    }

    // identifyUser can hold the state lock for seconds, and the game's thread must not wait on it
    @Test
    public void settingAPropertyDoesNotBlockTheCallerWhileTheStateLockIsHeld() throws Exception {
        final Session session = identifiedSession();
        final Lock stateLock = (Lock) get(Session.class, "stateLock", session);

        final CountDownLatch locked = new CountDownLatch(1);
        final CountDownLatch unlock = new CountDownLatch(1);
        latches.add(unlock);
        final Thread holder = new Thread(() -> {
            stateLock.lock();
            try {
                locked.countDown();
                unlock.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            } finally {
                stateLock.unlock();
            }
        });
        holder.start();
        assertTrue(locked.await(5, TimeUnit.SECONDS));

        // Another thread stands in for the game's, because the lock is reentrant for this one
        final ExecutorService game = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            game.submit(() -> Teak.setStringAttribute("tier", "gold")).get(2, TimeUnit.SECONDS);
        } finally {
            game.shutdown();
            unlock.countDown();
            holder.join(5000);
        }

        settle();
        setState(session, Session.State.Expiring);
        assertEquals("gold", stringAttribute(awaitSends(1).get(0), "tier"));
    }

    ///// Identify

    // A real identify whose users.json reply comes back after a second, with a property held for it
    private Session sessionIdentifyingWithAHeldProperty(String value, String reply) throws Exception {
        stubFor(post(urlEqualTo(USERS_PATH)).willReturn(aResponse().withStatus(200).withFixedDelay(1000).withBody(reply)));
        final Session session = newSession();
        set(Session.class, "userId", session, "profile_flush_user");
        set(Session.class, "currentSession", null, session);
        setState(session, Session.State.Configured);
        await("users.json request", () -> !findAll(postRequestedFor(urlEqualTo(USERS_PATH)).withRequestBody(containing("profile_flush_user"))).isEmpty());

        Teak.setStringAttribute("tier", value);
        await("held write", () -> heldCount() == 1);
        return session;
    }

    // The reply is handled under the state lock, and sets the country code first
    private static void awaitReply(Session session) throws Exception {
        await("identify reply", () -> REPLY_COUNTRY.equals(read(Session.class, "countryCode", session)));
        final Lock stateLock = (Lock) get(Session.class, "stateLock", session);
        stateLock.lock();
        stateLock.unlock();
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

    // What the identify reply leaves behind
    private static Session identifiedSession() throws Exception {
        final Session session = newSession();
        final UserProfile profile = newProfile(session);
        set(Session.class, "userId", session, "profile_flush_user");
        set(Session.class, "userProfile", session, profile);
        set(Session.class, "state", session, Session.State.UserIdentified);
        set(Session.class, "currentSession", null, session);
        final Method activate = UserProfile.class.getDeclaredMethod("activate", UserProfile.class);
        activate.setAccessible(true);
        activate.invoke(null, profile);
        settle();
        return session;
    }

    // Replaces the current session, as Teak.logout() or identifying another player does
    private static void logout() throws Exception {
        final Object before = get(Session.class, "currentSession", null);
        final Method logout = Session.class.getDeclaredMethod("logout");
        logout.setAccessible(true);
        logout.invoke(null);
        assertTrue("The session wasn't replaced", get(Session.class, "currentSession", null) != before);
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
        operationQueue().submit(() -> {}).get(5, TimeUnit.SECONDS);
        operationQueue().submit(() -> {}).get(5, TimeUnit.SECONDS);
    }

    @SuppressWarnings("unchecked")
    private static List<Object> heldWrites() throws Exception {
        return (List<Object>) get(UserProfile.class, "held", null);
    }

    // Read off operationQueue, so only after the writes that matter have settled
    private static int heldCount() {
        try {
            return heldWrites().size();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static void resetProfileWrites() throws Exception {
        operationQueue().submit(() -> {}).get(5, TimeUnit.SECONDS);
        set(UserProfile.class, "current", null, null);
        heldWrites().clear();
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
