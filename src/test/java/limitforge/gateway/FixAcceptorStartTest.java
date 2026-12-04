package limitforge.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class FixAcceptorStartTest {
    @Test
    void anAcceptorThatCannotBindReportsTheBindErrorAfterRetrying() {
        ServerOptions options = new ServerOptions();
        options.venue = ServerOptions.demoVenue();
        options.bind = "203.0.113.7"; // a documentation address: never local, so every bind fails
        options.fixPort = 0;
        options.httpPort = 0;
        RuntimeException e = assertThrows(RuntimeException.class, () -> LiveVenue.start(options).close());
        Throwable root = e;
        while (root.getCause() != null && !(root instanceof quickfix.RuntimeError)) root = root.getCause();
        assertEquals(quickfix.RuntimeError.class, root.getClass(), "the bind error, not a failure while cleaning up: " + e);
    }
}
