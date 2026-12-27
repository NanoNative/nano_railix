package dev.nanonative.railix.mesh;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Optional;
import java.util.function.Consumer;

public final class MeshListenerFixture {
    private MeshListenerFixture() {}

    public static MeshRuntime failSecondAccept(final Path config, final String build, final Consumer<Duration> reportRetryDelay)
            throws IOException, GeneralSecurityException, InterruptedException {
        return new MeshRuntime(MeshConfig.load(config), build, ignored -> Optional.empty(),
                (settings, id, callbacks) -> TlsMeshTransport.open(settings, id, callbacks, new ServerSocket() {
                    private int attempts;
                    private long failedAtNanos;

                    @Override
                    public Socket accept() throws IOException {
                        if (++attempts == 2) {
                            super.accept().close();
                            failedAtNanos = System.nanoTime();
                            throw new IOException("Transient accept failure");
                        }
                        if (attempts == 3) {
                            // Measure the listener's retry before accept blocks waiting for the peer.
                            reportRetryDelay.accept(Duration.ofNanos(System.nanoTime() - failedAtNanos));
                        }
                        return super.accept();
                    }
                }));
    }
}
