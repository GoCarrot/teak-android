package io.teak.app.test;

import java.util.ArrayList;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit.WireMockRule;

import net.jodah.concurrentunit.Waiter;

import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import io.teak.sdk.Request;
import io.teak.sdk.Teak;
import io.teak.sdk.TeakEvent;
import io.teak.sdk.configuration.AppConfiguration;
import io.teak.sdk.configuration.RemoteConfiguration;
import io.teak.sdk.core.Session;
import io.teak.sdk.core.TeakCore;
import io.teak.sdk.event.RemoteConfigurationEvent;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlMatching;
import static com.github.tomakehurst.wiremock.client.WireMock.verify;
import static org.mockito.Mockito.mock;

public class TeakHttpUnitTest extends TeakUnitTest {
    @Rule
    public WireMockRule wireMockRule = new WireMockRule(Request.MOCKED_PORT);

    @BeforeClass
    public static void setupWireMock() {
        // RemoteConfiguration for mocking
        Request.registerStaticEventListeners();
        final AppConfiguration appConfiguration = mock(AppConfiguration.class);
        final RemoteConfiguration remoteConfiguration =
                new RemoteConfiguration(appConfiguration,
                        "127.0.0.1",
                        null,
                        null,
                        "mock_gcm_sender_id",
                        "mock_firebase_app_id",
                        false,
                        false,
                        null,
                        null,
                        600,
                        new ArrayList<Teak.Channel.Category>(),
                        true);
        TeakEvent.postEvent(new RemoteConfigurationEvent(remoteConfiguration));
    }

    @Before
    public void resetWireMock() {
        WireMock.reset();
        // A session from an earlier test whose identify got no reply resends it on the retry ladder,
        // possibly into this test's server. The 404 ends the ladder; a test's own stub wins.
        stubFor(post(urlMatching("/games/.*/users.json")).atPriority(10).willReturn(aResponse().withStatus(404)));
    }

    // UserProfile's setters change the profile in place, so they run on the queue its sends run on
    protected static void onOperationQueue(Runnable runnable) throws Exception {
        final Field field = TeakCore.class.getDeclaredField("operationQueue");
        field.setAccessible(true);
        ((ExecutorService) field.get(null)).submit(runnable).get(5, TimeUnit.SECONDS);
    }
}
