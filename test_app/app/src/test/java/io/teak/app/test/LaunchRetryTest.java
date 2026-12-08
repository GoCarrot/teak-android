package io.teak.app.test;

import android.net.Uri;

import com.github.tomakehurst.wiremock.stubbing.Scenario;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import io.teak.sdk.Helpers;
import io.teak.sdk.Request;
import io.teak.sdk.Teak;
import io.teak.sdk.TeakConfiguration;
import io.teak.sdk.TeakEvent;
import io.teak.sdk.TeakInstance;
import io.teak.sdk.configuration.AppConfiguration;
import io.teak.sdk.configuration.DebugConfiguration;
import io.teak.sdk.configuration.RemoteConfiguration;
import io.teak.sdk.core.DeepLink;
import io.teak.sdk.core.LaunchDataSource;
import io.teak.sdk.core.Session;
import io.teak.sdk.core.TeakCore;
import io.teak.sdk.core.UserProfile;
import io.teak.sdk.event.RemoteConfigurationEvent;
import io.teak.sdk.json.JSONObject;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.findAll;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.RETURNS_DEFAULTS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.any;

/**
 * What a launch hears while settings.json and users.json are still being retried.
 */
public class LaunchRetryTest extends TeakHttpUnitTest {
    private static final String USERS_PATH = "/games/" + TestAppId + "/users.json";
    private static final String SETTINGS_PATH = "/test/settings.json";
    private static final String PROFILE_JSON = "{\"context\":\"c\",\"string_attributes\":{\"tier\":null},\"number_attributes\":{}}";
    // Long enough to tell a callback made on the first failure from one made after the resend
    private static final int RUNG_SECONDS = 3;

    private RemoteConfiguration originalRemoteConfiguration;
    private TeakInstance originalInstance;
    private Object originalCurrentSession;

    @Before
    public void setUp() throws Exception {
        Request.setTeakApiKey("test_teak_api_key");
        originalRemoteConfiguration = (RemoteConfiguration) get(Request.class, "remoteConfiguration", null);
        useRetries(RUNG_SECONDS);

        originalInstance = Teak.Instance;
        // The setters read no instance state
        Teak.Instance = mock(TeakInstance.class, CALLS_REAL_METHODS);

        originalCurrentSession = get(Session.class, "currentSession", null);
        set(Session.class, "currentSession", null, null);
        resetQueues();
    }

    @After
    public void tearDown() throws Exception {
        resetQueues();
        set(Session.class, "currentSession", null, originalCurrentSession);
        Teak.Instance = originalInstance;
        set(Request.class, "remoteConfiguration", null, originalRemoteConfiguration);
    }

    @Test
    public void identifyCallsBackOnTheFirstFailureAndAgainWhenTheResendAnswers() throws Exception {
        usersFailsThen("{\"country_code\":\"AA\",\"user_profile\":" + PROFILE_JSON + "}");
        stubFor(post(urlEqualTo("/me/profile")).willReturn(aResponse().withStatus(200).withBody("{}")));
        final Session session = identifyingSession();
        Teak.setStringAttribute("tier", "gold");
        final CountDownLatch queuedCall = new CountDownLatch(1);
        Session.whenUserIdIsReadyRun(s -> queuedCall.countDown());

        assertTrue("The queued call waited for the resend", queuedCall.await(2, TimeUnit.SECONDS));
        assertEquals(1, userSends().size());
        assertTrue("No user data event", queued(Teak.UserDataEvent.class));
        settle();
        assertEquals("The write made while identifying was dropped", 1, heldCount());

        await("resend", () -> userSends().size() == 2);
        drainRequests();
        settle();
        assertEquals(requestId(userSends().get(0)), requestId(userSends().get(1)));
        assertEquals("AA", get(Session.class, "countryCode", session));
        assertEquals(0, heldCount());
        await("the held write", () -> !findAll(postRequestedFor(urlEqualTo("/me/profile")).withRequestBody(containing("gold"))).isEmpty());
    }

    @Test
    public void retriedDeepLinkIsRoutedWhenTheLaunchRoutedNone() throws Exception {
        final List<String> routed = routesTaken("/launch", "/late");

        retriedDeepLinkAnswer(launchData(null), launchData("/late"));

        await("the late route", () -> !routed.isEmpty());
        assertEquals(Arrays.asList("/late"), routed);
    }

    // Routing a second link can claim its reward twice
    @Test
    public void retriedDeepLinkIsIgnoredWhenTheLaunchAlreadyRoutedOne() throws Exception {
        final List<String> routed = routesTaken("/launch", "/late");

        retriedDeepLinkAnswer(launchData("/launch"), launchData("/late"));

        assertEquals(Arrays.asList("/launch"), routed);
    }

    // The link couldn't be resolved offline, so the server's answer is the first sight of its reward
    @Test
    public void retriedDeepLinkClaimsTheRewardOfALaunchThatHadNoAttribution() throws Exception {
        final List<String> routed = routesTaken("/late");

        dispatchLateRewardLink(mock(Teak.LaunchData.class));

        assertTrue(queued(Teak.RewardClaimEvent.class));
        await("the late route", () -> !routed.isEmpty());
    }

    // A notification already claimed its reward at launch
    @Test
    public void retriedDeepLinkDoesNotClaimAgainForAnAttributedLaunch() throws Exception {
        final List<String> routed = routesTaken("/late");

        dispatchLateRewardLink(launchData(null));

        assertFalse(queued(Teak.RewardClaimEvent.class));
        await("the late route", () -> !routed.isEmpty());
    }

    // A deep link carrying a reward, arriving after the launch was dispatched
    private static void dispatchLateRewardLink(Teak.LaunchData dispatched) throws Exception {
        useEndpoints("{\"rewards.gocarrot.com\":{\"/late_reward/clicks\":{\"blackhole\":true}}}");
        enableTeak();
        final Session session = identifiedSession();
        set(Session.class, "dispatchedLaunchData", session, dispatched);
        final Teak.AttributedLaunchData late = launchData("/late");
        set(Teak.AttributedLaunchData.class, "rewardId", late, "late_reward");

        final CountDownLatch claimAnswered = holdRequests();
        final Method dispatch = Session.class.getDeclaredMethod("dispatchLateDeepLink", LaunchDataSource.class, String.class);
        dispatch.setAccessible(true);
        dispatch.invoke(session, sourceFor(late), "https://example.com/late");
        // A claim is sent from the session's queue
        ((ExecutorService) get(Session.class, "executionQueue", session)).submit(() -> {}).get(5, TimeUnit.SECONDS);
        // So the answer's event is queued rather than posted
        set(Session.class, "state", session, Session.State.Expiring);
        claimAnswered.countDown();
        drainRequests();
    }

    // A push token or advertising id arriving during the retries identifies again right away
    @Test
    public void retriedDeepLinkIsRoutedAfterANewerIdentifyAnswered() throws Exception {
        final List<String> routed = routesTaken("/late");
        stubFor(post(urlEqualTo(USERS_PATH)).atPriority(1).withRequestBody(containing("do_not_track_event")).willReturn(aResponse().withStatus(200).withBody("{\"country_code\":\"BB\"}")));
        final Session session = launchingSession(launchData(null), launchData("/late"));
        await("first failure", () -> state(session) == Session.State.UserIdentified);

        identify(session);
        await("newer answer", () -> "BB".equals(read(Session.class, "countryCode", session)));
        await("resend", () -> userSends().size() == 3);
        drainRoutes(session);

        await("the late route", () -> !routed.isEmpty());
    }

    // An identify that fails once, so the launch is dispatched, and then answers with a deep link
    private static void retriedDeepLinkAnswer(Teak.AttributedLaunchData atLaunch, Teak.AttributedLaunchData fromServer) throws Exception {
        final Session session = launchingSession(atLaunch, fromServer);
        await("resend", () -> userSends().size() == 2);
        drainRoutes(session);
        assertEquals("AA", get(Session.class, "countryCode", session));
    }

    private static Session launchingSession(Teak.AttributedLaunchData atLaunch, Teak.AttributedLaunchData fromServer) throws Exception {
        usersFailsThen("{\"country_code\":\"AA\",\"deep_link\":\"https://example.com/late\"}");
        when(atLaunch.mergeDeepLink(any())).thenReturn(fromServer);
        // Dispatch waits for deep link registration, which a game's first activity finishes
        ((FutureTask<?>) get(Teak.class, "waitForDeepLink", null)).run();
        final Session session = newSession();
        set(Session.class, "launchDataSource", session, sourceFor(atLaunch));
        configure(session);
        return session;
    }

    private static void drainRoutes(Session session) throws Exception {
        drainRequests();
        ((ExecutorService) get(Session.class, "executionQueue", session)).submit(() -> {}).get(5, TimeUnit.SECONDS);
        // Route handlers run on their own queue
        ((ExecutorService) get(DeepLink.class, "executor", null)).submit(() -> {}).get(5, TimeUnit.SECONDS);
    }

    // The paths whose route handlers have run
    private static List<String> routesTaken(String... paths) throws Exception {
        DeepLink.routes.clear();
        final List<String> routed = new CopyOnWriteArrayList<>();
        for (String path : paths) {
            Teak.registerDeepLink(path, "", "", new Teak.DeepLink() {
                @Override
                public void call(Map<String, Object> parameters) {
                    routed.add(path);
                }
            });
        }
        await("routes", () -> DeepLink.routes.size() == paths.length);
        return routed;
    }

    private static Teak.AttributedLaunchData launchData(String path) throws Exception {
        final Teak.AttributedLaunchData launchData = mock(Teak.AttributedLaunchData.class);
        if (path != null) {
            // Uri.parse returns nothing in unit tests
            final Uri uri = mock(Uri.class);
            when(uri.toString()).thenReturn("teak" + TestAppId + "://" + path);
            set(Teak.AttributedLaunchData.class, "deepLink", launchData, uri);
        }
        return launchData;
    }

    private static LaunchDataSource sourceFor(Teak.LaunchData launchData) throws Exception {
        final Constructor<LaunchDataSource> constructor = LaunchDataSource.class.getDeclaredConstructor(Future.class);
        constructor.setAccessible(true);
        return constructor.newInstance(Helpers.futureForValue(launchData));
    }

    @Test
    public void identifyThatRunsOutOfRetriesDropsTheHeldWrites() throws Exception {
        useRetries(1);
        stubFor(post(urlEqualTo(USERS_PATH)).willReturn(aResponse().withStatus(503).withFixedDelay(500).withBody("{}")));
        identifyingSession();
        Teak.setStringAttribute("tier", "gold");
        await("held write", () -> heldCount() == 1);

        await("resend", () -> userSends().size() == 2);
        await("held writes released", () -> heldCount() == 0);
    }

    @Test
    public void identifyRunningOutLeavesTheHeldWritesForANewerOne() throws Exception {
        stubFor(post(urlEqualTo(USERS_PATH)).willReturn(aResponse().withStatus(503).withBody("{}")));
        stubFor(post(urlEqualTo(USERS_PATH)).atPriority(1).withRequestBody(containing("do_not_track_event")).inScenario("newer").whenScenarioStateIs(Scenario.STARTED).willReturn(aResponse().withStatus(503).withBody("{}")).willSetStateTo("up"));
        stubFor(post(urlEqualTo(USERS_PATH)).atPriority(1).withRequestBody(containing("do_not_track_event")).inScenario("newer").whenScenarioStateIs("up").willReturn(aResponse().withStatus(200).withBody("{\"user_profile\":" + PROFILE_JSON + "}")));
        stubFor(post(urlEqualTo("/me/profile")).willReturn(aResponse().withStatus(200).withBody("{}")));
        final Session session = identifyingSession();
        await("first failure", () -> state(session) == Session.State.UserIdentified);
        Teak.setStringAttribute("tier", "gold");
        // The newer identify's resend has to come after the older one gives up
        Thread.sleep(1000);
        identify(session);

        await("both resends", () -> userSends().size() == 4);
        await("the held write", () -> !findAll(postRequestedFor(urlEqualTo("/me/profile")).withRequestBody(containing("gold"))).isEmpty());
    }

    @Test
    public void failedReidentifyKeepsWhatTheServerSaid() throws Exception {
        useRetries();
        stubFor(post(urlEqualTo(USERS_PATH)).willReturn(aResponse().withStatus(503).withBody("{}")));
        final Session session = newSession();
        set(Session.class, "userId", session, "launch_retry_user");
        set(Session.class, "additionalData", session, new JSONObject("{\"k\":\"v\"}"));
        set(Session.class, "state", session, Session.State.UserIdentified);
        set(Session.class, "currentSession", null, session);
        final DebugConfiguration debugConfiguration = TeakConfiguration.get().debugConfiguration;
        debugConfiguration.setLogPreferences(false, true);

        identify(session);
        await("users.json", () -> userSends().size() == 1);
        drainRequests();

        assertEquals("v", ((JSONObject) get(Session.class, "additionalData", session)).getString("k"));
        assertEquals(true, get(DebugConfiguration.class, "logRemote", debugConfiguration));
    }

    // A push token or advertising id arriving during the retries identifies again right away
    @Test
    public void olderAnswerDoesNotReplaceANewerOne() throws Exception {
        usersFailsThen("{\"country_code\":\"AA\",\"session_id\":\"launch\"}");
        stubFor(post(urlEqualTo(USERS_PATH)).atPriority(1).withRequestBody(containing("do_not_track_event")).willReturn(aResponse().withStatus(200).withBody("{\"country_code\":\"BB\"}")));
        final Session session = identifyingSession();
        await("first failure", () -> state(session) == Session.State.UserIdentified);

        identify(session);
        await("newer answer", () -> "BB".equals(read(Session.class, "countryCode", session)));
        await("resend", () -> userSends().size() == 3);
        drainRequests();

        assertEquals("BB", get(Session.class, "countryCode", session));
        // Only the launch identify is told the server session
        assertEquals("launch", get(Session.class, "serverSessionId", session));
    }

    @Test
    public void answerForAReplacedSessionIsIgnored() throws Exception {
        usersFailsThen("{\"country_code\":\"AA\"}");
        final Session session = identifyingSession();
        await("first failure", () -> state(session) == Session.State.UserIdentified);

        final Method logout = Session.class.getDeclaredMethod("logout");
        logout.setAccessible(true);
        logout.invoke(null);
        await("resend", () -> userSends().size() == 2);
        drainRequests();

        assertNull(get(Session.class, "countryCode", session));
    }

    // Offline, a claim is as slow as its retries, and the rest of the session can't wait for it
    @Test
    public void rewardClaimInFlightDoesNotHoldTheSessionQueue() throws Exception {
        // Blackholed, so the claim never reaches the real rewards host
        useEndpoints("{\"rewards.gocarrot.com\":{\"/launch_reward/clicks\":{\"blackhole\":true}}}");
        enableTeak();
        final Session session = identifiedSession();
        final Teak.AttributedLaunchData launchData = mock(Teak.AttributedLaunchData.class);
        set(Teak.AttributedLaunchData.class, "rewardId", launchData, "launch_reward");

        final CountDownLatch claimAnswered = holdRequests();
        final Method claim = Session.class.getDeclaredMethod("checkLaunchDataForRewardAndPostEvents", Teak.AttributedLaunchData.class);
        claim.setAccessible(true);
        claim.invoke(session, launchData);

        final CountDownLatch laterCall = new CountDownLatch(1);
        Session.whenUserIdIsReadyRun(s -> laterCall.countDown());
        final boolean ran = laterCall.await(2, TimeUnit.SECONDS);

        // Out of UserIdentified, an event is queued where it can be seen. Released before asserting, so
        // a failure doesn't leave the request queue held for the tests after this one.
        set(Session.class, "state", session, Session.State.Expiring);
        claimAnswered.countDown();

        assertTrue("The session queue waited for the claim", ran);
        await("reward event", () -> queued(Teak.RewardClaimEvent.class));
    }

    // An outage page isn't JSON, and a launch still has to be configured
    @Test
    public void settingsDefaultsApplyOnTheFirstFailureAndTheRealOnesWhenTheyArrive() throws Exception {
        final List<RemoteConfiguration> applied = new CopyOnWriteArrayList<>();
        TeakEvent.addEventListener(event -> {
            if (event.eventType.equals(RemoteConfigurationEvent.Type)) {
                applied.add(((RemoteConfigurationEvent) event).remoteConfiguration);
            }
        });
        stubFor(post(urlEqualTo(SETTINGS_PATH)).inScenario("settings").whenScenarioStateIs(Scenario.STARTED).willReturn(aResponse().withStatus(503).withBody("<html>503</html>")).willSetStateTo("up"));
        stubFor(post(urlEqualTo(SETTINGS_PATH)).inScenario("settings").whenScenarioStateIs("up").willReturn(aResponse().withStatus(200).withBody("{\"auth\":\"settled.example\"}")));

        final Method method = RemoteConfiguration.class.getDeclaredMethod("settingsCallback", AppConfiguration.class);
        method.setAccessible(true);
        Request.submit(null, "POST", SETTINGS_PATH, new HashMap<>(), Session.NullSession,
            (Request.Callback) method.invoke(null, TeakConfiguration.get().appConfiguration));

        await("defaults", () -> applied.size() == 1);
        assertEquals(1, findAll(postRequestedFor(urlEqualTo(SETTINGS_PATH))).size());
        assertEquals("gocarrot.com", applied.get(0).getHostnameForEndpoint("/me"));

        await("real settings", () -> applied.size() == 2);
        assertEquals("settled.example", applied.get(1).getHostnameForEndpoint("/me"));
    }

    @Test
    public void failureIsReportedOnceHoweverTheRetriesEnd() throws Exception {
        final String outage = "<html>503</html>";
        stubFor(post(urlEqualTo(SETTINGS_PATH)).willReturn(aResponse().withStatus(503).withBody(outage)));

        useRetries(1, 1);
        assertEquals(Arrays.asList("599 {}", "exhausted"), outcomes());

        useRetries();
        assertEquals(Arrays.asList("599 {}", "exhausted"), outcomes());
    }

    @Test
    public void callbackThatThrowsOnTheFirstFailureStillGetsItsResend() throws Exception {
        useRetries(1);
        stubFor(post(urlEqualTo(SETTINGS_PATH)).willReturn(aResponse().withStatus(503).withBody("{}")));

        Request.submit(null, "POST", SETTINGS_PATH, new HashMap<>(), Session.NullSession, new Request.EarlyFailureCallback() {
            @Override
            public void onRequestCompleted(int responseCode, String responseBody) {
                throw new IllegalStateException("from the callback");
            }

            @Override
            public void onRetriesExhausted() {
            }
        });

        await("resend", () -> findAll(postRequestedFor(urlEqualTo(SETTINGS_PATH))).size() == 2);
    }

    // Everything an early failure callback hears about one send
    private static List<String> outcomes() throws Exception {
        final List<String> heard = new CopyOnWriteArrayList<>();
        Request.submit(null, "POST", SETTINGS_PATH, new HashMap<>(), Session.NullSession, new Request.EarlyFailureCallback() {
            @Override
            public void onRequestCompleted(int responseCode, String responseBody) {
                heard.add(responseCode + " " + responseBody);
            }

            @Override
            public void onRetriesExhausted() {
                heard.add("exhausted");
            }
        });
        await("the retries to run out", () -> heard.contains("exhausted"));
        return heard;
    }

    ///// Server

    private static void usersFailsThen(String answer) {
        stubFor(post(urlEqualTo(USERS_PATH)).inScenario("users").whenScenarioStateIs(Scenario.STARTED).willReturn(aResponse().withStatus(503).withFixedDelay(500).withBody("{}")).willSetStateTo("up"));
        stubFor(post(urlEqualTo(USERS_PATH)).inScenario("users").whenScenarioStateIs("up").willReturn(aResponse().withStatus(200).withBody(answer)));
    }

    private static void useRetries(int... seconds) throws Exception {
        final StringBuilder times = new StringBuilder();
        for (int s : seconds) {
            times.append(times.length() == 0 ? "" : ",").append(s);
        }
        final String retry = "{\"retry\":{\"jitter\":0,\"times\":[" + times + "]}}";
        useEndpoints("{\"127.0.0.1\":{\"" + USERS_PATH + "\":" + retry + ",\"" + SETTINGS_PATH + "\":" + retry + "}}");
    }

    private static void useEndpoints(String endpoints) throws Exception {
        set(Request.class, "remoteConfiguration", null,
            new RemoteConfiguration(mock(AppConfiguration.class), "127.0.0.1", null, null,
                "mock_gcm_sender_id", "mock_firebase_app_id", false, false, new JSONObject(endpoints), null,
                0, new ArrayList<Teak.Channel.Category>(), true));
    }

    private static List<LoggedRequest> userSends() {
        return findAll(postRequestedFor(urlEqualTo(USERS_PATH)));
    }

    private static String requestId(LoggedRequest request) {
        return new JSONObject(request.getBodyAsString()).getString("request_id");
    }

    ///// Session

    private static Session newSession() throws Exception {
        final Constructor<Session> constructor = Session.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        final Session session = constructor.newInstance();
        // Set after construction, which would otherwise move straight on to Configured. No
        // heartbeat, so reaching UserIdentified doesn't ping the real server.
        TeakConfiguration.get().remoteConfiguration = (RemoteConfiguration) get(Request.class, "remoteConfiguration", null);
        return session;
    }

    private static Session identifiedSession() throws Exception {
        final Session session = newSession();
        set(Session.class, "userId", session, "launch_retry_user");
        set(Session.class, "state", session, Session.State.UserIdentified);
        set(Session.class, "currentSession", null, session);
        return session;
    }

    // isEnabled() isn't visible from here
    private static void enableTeak() {
        Teak.Instance = mock(TeakInstance.class,
            invocation -> "isEnabled".equals(invocation.getMethod().getName()) ? true : RETURNS_DEFAULTS.answer(invocation));
    }

    // Nothing is sent until the latch is released
    private static CountDownLatch holdRequests() throws Exception {
        final CountDownLatch release = new CountDownLatch(1);
        ((ExecutorService) get(Request.class, "requestExecutor", null)).execute(() -> {
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
        });
        return release;
    }

    // A real identify, on its way
    private static Session identifyingSession() throws Exception {
        final Session session = newSession();
        configure(session);
        return session;
    }

    private static void configure(Session session) throws Exception {
        set(Session.class, "userId", session, "launch_retry_user");
        set(Session.class, "currentSession", null, session);
        final Method setState = Session.class.getDeclaredMethod("setState", Session.State.class);
        setState.setAccessible(true);
        assertTrue((Boolean) setState.invoke(session, Session.State.Configured));
        await("users.json", () -> !userSends().isEmpty());
    }

    private static void identify(Session session) throws Exception {
        final Method identifyUser = Session.class.getDeclaredMethod("identifyUser");
        identifyUser.setAccessible(true);
        identifyUser.invoke(session);
    }

    private static Session.State state(Session session) {
        return (Session.State) read(Session.class, "state", session);
    }

    private static boolean queued(Class<?> type) {
        for (Object event : (List<?>) read(Session.class, "userIdReadyEventBusQueue", null)) {
            if (type.isInstance(event)) return true;
        }
        return false;
    }

    ///// Queues

    private static ExecutorService operationQueue() throws Exception {
        return (ExecutorService) get(TeakCore.class, "operationQueue", null);
    }

    private static void settle() throws Exception {
        operationQueue().submit(() -> {}).get(5, TimeUnit.SECONDS);
    }

    // The mock server logs a send before its reply is handled
    private static void drainRequests() throws Exception {
        ((ExecutorService) get(Request.class, "requestExecutor", null)).submit(() -> {}).get(5, TimeUnit.SECONDS);
    }

    private static int heldCount() {
        try {
            return ((List<?>) get(UserProfile.class, "held", null)).size();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static void resetQueues() throws Exception {
        settle();
        set(UserProfile.class, "current", null, null);
        ((List<?>) get(UserProfile.class, "held", null)).clear();
        ((List<?>) get(Session.class, "userIdReadyEventBusQueue", null)).clear();
        ((List<?>) get(Session.class, "userIdReadyRunnableQueue", null)).clear();
    }

    private static void await(String what, BooleanSupplier condition) throws Exception {
        final long deadline = System.currentTimeMillis() + (RUNG_SECONDS + 3) * 1000;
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
