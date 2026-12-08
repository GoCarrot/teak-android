import org.junit.Test;

import java.util.Map;

import io.teak.sdk.raven.Raven;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

// Deliberately has no package declaration: R8 can move exception classes into the default package.
public class DefaultPackageThrowableTest {

    private static class RepackagedException extends Exception {
        RepackagedException() {
            super("boom");
        }
    }

    @Test
    public void throwableWithoutAPackageIsReportedWithoutAModule() {
        final Map<String, Object> exception = Raven.throwableToMap(new RepackagedException());

        assertEquals("RepackagedException", exception.get("type"));
        assertEquals("boom", exception.get("value"));
        assertFalse(exception.containsKey("module"));
    }

    @Test
    public void throwableWithAPackageKeepsItsModule() {
        final Map<String, Object> exception = Raven.throwableToMap(new Raven.ReportTestException("1.2.3"));

        assertEquals("io.teak.sdk.raven", exception.get("module"));
    }
}
