package io.teak.app.test;

import com.github.tomakehurst.wiremock.stubbing.Scenario;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.teak.sdk.Request;
import io.teak.sdk.Teak;
import io.teak.sdk.configuration.AppConfiguration;
import io.teak.sdk.configuration.RemoteConfiguration;
import io.teak.sdk.core.Session;
import io.teak.sdk.json.JSONObject;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.findAll;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * The retry ladder a request gets when the server's settings name none, and how settings change it.
 */
public class RequestRetryTest extends TeakHttpUnitTest {
    private static final float[] DEFAULT_TIMES = {2.0f, 10.0f, 30.0f};
    private static final float[] NO_RETRIES = {};
    private static final int READ_TIMEOUT_MS = 1000;

    private RemoteConfiguration originalRemoteConfiguration;

    @Before
    public void saveRemoteConfiguration() throws Exception {
        Request.setTeakApiKey("test_teak_api_key");
        originalRemoteConfiguration = (RemoteConfiguration) remoteConfigurationField().get(null);
    }

    @After
    public void restoreRemoteConfiguration() throws Exception {
        remoteConfigurationField().set(null, originalRemoteConfiguration);
    }

    private static Field remoteConfigurationField() throws Exception {
        final Field field = Request.class.getDeclaredField("remoteConfiguration");
        field.setAccessible(true);
        return field;
    }

    // Null endpoints leaves the SDK's own fallback endpoint configuration in place
    private static void useEndpoints(String endpoints) throws Exception {
        remoteConfigurationField().set(null,
            new RemoteConfiguration(mock(AppConfiguration.class), "127.0.0.1", null, null,
                "mock_gcm_sender_id", "mock_firebase_app_id", false, false,
                endpoints == null ? null : new JSONObject(endpoints), null,
                600, new ArrayList<Teak.Channel.Category>(), true, READ_TIMEOUT_MS));
    }

    private static class Recorder implements Request.Callback {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicInteger code = new AtomicInteger();

        @Override
        public void onRequestCompleted(int responseCode, String responseBody) {
            code.set(responseCode);
            latch.countDown();
        }
    }

    // Takes about 15s, since it waits out the first two rungs of the real ladder
    @Test
    public void noReplyAndServerErrorClimbTheDefaultLadder() throws Exception {
        useEndpoints("{}");
        final String path = "/test/default_ladder";
        stubFor(post(urlEqualTo(path)).inScenario("ladder")
                    .whenScenarioStateIs(Scenario.STARTED)
                    .willReturn(aResponse().withStatus(200).withBody("{}").withFixedDelay(READ_TIMEOUT_MS * 2))
                    .willSetStateTo("timed out"));
        stubFor(post(urlEqualTo(path)).inScenario("ladder")
                    .whenScenarioStateIs("timed out")
                    .willReturn(aResponse().withStatus(500).withBody("{}"))
                    .willSetStateTo("failed"));
        stubFor(post(urlEqualTo(path)).inScenario("ladder")
                    .whenScenarioStateIs("failed")
                    .willReturn(aResponse().withStatus(200).withBody("{}")));

        final Recorder recorder = new Recorder();
        Request.submit(null, "POST", path, new HashMap<>(), Session.NullSession, recorder);
        assertTrue("callback never ran", recorder.latch.await(30, TimeUnit.SECONDS));
        assertEquals(200, recorder.code.get());

        final List<LoggedRequest> sends = findAll(postRequestedFor(urlEqualTo(path)));
        assertEquals(3, sends.size());

        // 2s ± 2s after the read timeout gives up, then 10s ± 2s after the 500
        assertGap(sends.get(0), sends.get(1), READ_TIMEOUT_MS, READ_TIMEOUT_MS + 4000);
        assertGap(sends.get(1), sends.get(2), 8000, 12000);

        final String requestId = requestId(sends.get(0));
        assertEquals(requestId, requestId(sends.get(1)));
        assertEquals(requestId, requestId(sends.get(2)));
    }

    private static void assertGap(LoggedRequest first, LoggedRequest second, long atLeastMs, long atMostMs) {
        final long gap = second.getLoggedDate().getTime() - first.getLoggedDate().getTime();
        assertTrue("resent after " + gap + "ms", gap >= atLeastMs - 250 && gap <= atMostMs + 1500);
    }

    private static String requestId(LoggedRequest request) {
        return new JSONObject(request.getBodyAsString()).getString("request_id");
    }

    @Test
    public void emptyTimesFromTheServerTurnsRetriesOff() throws Exception {
        final String path = "/test/no_ladder";
        useEndpoints("{\"127.0.0.1\":{\"" + path + "\":{\"retry\":{\"times\":[]}}}}");
        stubFor(post(urlEqualTo(path)).willReturn(aResponse().withStatus(500).withBody("{}")));

        // The callback waits for the last attempt, so a scheduled resend would hold it back
        final Recorder recorder = new Recorder();
        Request.submit(null, "POST", path, new HashMap<>(), Session.NullSession, recorder);
        assertTrue("callback never ran", recorder.latch.await(1, TimeUnit.SECONDS));
        assertEquals(500, recorder.code.get());
        assertEquals(1, findAll(postRequestedFor(urlEqualTo(path))).size());
    }

    @Test
    public void fallbackEndpointConfigurationUsesTheDefaultLadder() throws Exception {
        useEndpoints(null);

        assertArrayEquals(DEFAULT_TIMES, times("gocarrot.com", "/me/events"), 0.0f);
        assertEquals(2.0f, (Float) retryValue("gocarrot.com", "/me/events", "jitter"), 0.0f);
    }

    // Read off the request, since a mocked send can't be pointed at the parsnip hostname
    @Test
    public void parsnipSendsOnlyRetryWhenTheServerAsks() throws Exception {
        useEndpoints("{}");
        assertArrayEquals(NO_RETRIES, times("parsnip.gocarrot.com", "/notification_received"), 0.0f);
        assertArrayEquals(NO_RETRIES, times("parsnip.gocarrot.com", "/batch"), 0.0f);

        useEndpoints("{\"parsnip.gocarrot.com\":{\"/batch\":{\"retry\":{\"times\":[5]}}}}");
        assertArrayEquals(new float[] {5.0f}, times("parsnip.gocarrot.com", "/batch"), 0.0f);
    }

    private static float[] times(String hostname, String endpoint) throws Exception {
        return (float[]) retryValue(hostname, endpoint, "times");
    }

    private static Object retryValue(String hostname, String endpoint, String name) throws Exception {
        final Request request = new Request(hostname, endpoint, new HashMap<>(), Session.NullSession, null, false);
        final Field retryField = Request.class.getDeclaredField("retry");
        retryField.setAccessible(true);
        final Object retry = retryField.get(request);
        final Field field = retry.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(retry);
    }
}
