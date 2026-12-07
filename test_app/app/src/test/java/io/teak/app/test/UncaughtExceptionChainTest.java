package io.teak.app.test;

import com.google.common.util.concurrent.ListenableFuture;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.InOrder;
import org.mockito.MockedStatic;
import org.mockito.junit.MockitoJUnitRunner;

import java.lang.reflect.Field;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import androidx.work.ExistingWorkPolicy;
import androidx.work.OneTimeWorkRequest;
import androidx.work.Operation;
import androidx.work.WorkManager;
import io.teak.sdk.TeakConfiguration;
import io.teak.sdk.raven.Raven;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

// Raven reports an uncaught exception and then hands it to whichever default handler it replaced,
// so the host's crash reporter still sees it and the platform still ends the process.
@RunWith(MockitoJUnitRunner.class)
public class UncaughtExceptionChainTest extends TeakUnitTest {

    private Thread.UncaughtExceptionHandler originalHandler;
    private Thread.UncaughtExceptionHandler previousHandler;
    private final List<Thread> handledThreads = new ArrayList<>();
    private final List<Throwable> handledThrowables = new ArrayList<>();

    @Before
    public void installPreviousHandler() {
        originalHandler = Thread.getDefaultUncaughtExceptionHandler();
        previousHandler = (thread, ex) -> {
            handledThreads.add(thread);
            handledThrowables.add(ex);
        };
        Thread.setDefaultUncaughtExceptionHandler(previousHandler);
    }

    @After
    public void restoreHandler() {
        Thread.setDefaultUncaughtExceptionHandler(originalHandler);
    }

    private Raven installRaven() {
        final Raven raven = new Raven(context, "app", TeakConfiguration.get(), objectFactory);
        raven.setAsUncaughtExceptionHandler();
        return raven;
    }

    private static Thread crashOnBackgroundThread(Throwable ex) throws InterruptedException {
        final Thread crasher = new Thread(() -> UncaughtExceptionChainTest.<RuntimeException>sneakyThrow(ex));
        crasher.start();
        crasher.join(10000);
        return crasher;
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> void sneakyThrow(Throwable ex) throws T {
        throw (T) ex;
    }

    private static Object field(Raven raven, String name) throws Exception {
        final Field field = Raven.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(raven);
    }

    private static int queuedReportCount(Raven raven) throws Exception {
        return ((List<?>) field(raven, "queuedReports")).size();
    }

    @Test
    public void uncaughtExceptionReachesThePreviousHandlerAndIsReported() throws Exception {
        final Raven raven = installRaven();
        final RuntimeException boom = new RuntimeException("boom");

        final Thread crasher = crashOnBackgroundThread(boom);

        assertEquals(1, handledThrowables.size());
        assertSame(boom, handledThrowables.get(0));
        assertSame(crasher, handledThreads.get(0));
        assertEquals(1, queuedReportCount(raven));
    }

    @Test
    public void outOfMemoryErrorReachesThePreviousHandlerUnreported() throws Exception {
        final Raven raven = installRaven();
        final OutOfMemoryError oom = new OutOfMemoryError("oom");

        crashOnBackgroundThread(oom);

        assertEquals(1, handledThrowables.size());
        assertSame(oom, handledThrowables.get(0));
        assertEquals(0, queuedReportCount(raven));
    }

    @Test
    public void previousHandlerStillRunsWhenReportingThrows() throws Exception {
        installRaven();
        final RuntimeException unreportable = new RuntimeException("boom") {
            @Override
            public StackTraceElement[] getStackTrace() {
                throw new IllegalStateException("no stack trace");
            }
        };

        crashOnBackgroundThread(unreportable);

        assertEquals(1, handledThrowables.size());
        assertSame(unreportable, handledThrowables.get(0));
    }

    @Test
    public void noPreviousHandlerIsNotAnError() throws Exception {
        Thread.setDefaultUncaughtExceptionHandler(null);
        final Raven raven = installRaven();

        raven.uncaughtException(Thread.currentThread(), new RuntimeException("boom"));

        assertEquals(1, queuedReportCount(raven));
    }

    // The previous handler ends the process, so the report has to be stored before it runs.
    @Test
    public void reportIsStoredBeforeThePreviousHandlerRuns() throws Exception {
        final Thread.UncaughtExceptionHandler previous = mock(Thread.UncaughtExceptionHandler.class);
        Thread.setDefaultUncaughtExceptionHandler(previous);
        final Raven raven = installRaven();

        final Field endpoint = Raven.class.getDeclaredField("endpoint");
        endpoint.setAccessible(true);
        endpoint.set(raven, new URL("https://sentry.invalid/api/1/store/"));

        final WorkManager workManager = mock(WorkManager.class);
        final Operation operation = mock(Operation.class);
        @SuppressWarnings("unchecked")
        final ListenableFuture<Operation.State.SUCCESS> result = mock(ListenableFuture.class);
        when(operation.getResult()).thenReturn(result);
        when(workManager.enqueueUniqueWork(anyString(), any(ExistingWorkPolicy.class), any(OneTimeWorkRequest.class))).thenReturn(operation);

        final RuntimeException boom = new RuntimeException("boom");
        try (MockedStatic<WorkManager> workManagers = mockStatic(WorkManager.class)) {
            workManagers.when(() -> WorkManager.getInstance(any())).thenReturn(workManager);
            raven.uncaughtException(Thread.currentThread(), boom);
        }

        final InOrder order = inOrder(result, previous);
        order.verify(result).get(anyLong(), any(TimeUnit.class));
        order.verify(previous).uncaughtException(Thread.currentThread(), boom);
    }
}
