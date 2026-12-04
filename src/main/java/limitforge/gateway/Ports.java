package limitforge.gateway;

import java.io.IOException;
import java.net.ServerSocket;

final class Ports {
    private Ports() {
    }

    /** A currently free TCP port (for "port 0" options where the listener cannot report its own port). */
    static int free() {
        try (ServerSocket socket = new ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException("no free port: " + e.getMessage(), e);
        }
    }
}
