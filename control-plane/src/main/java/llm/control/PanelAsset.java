package llm.control;

import llm.log.StartupFailures;

import java.io.IOException;
import java.io.InputStream;

/**
 * The admin panel shell: one static HTML page served at {@code GET /}. It is
 * read once at startup and holds no data and no secrets; every value the
 * page shows arrives through the token-gated JSON routes.
 */
public final class PanelAsset {

    private static final String RESOURCE = "/panel/index.html";

    private PanelAsset() {
    }

    /** Reads the classpath bytes; the caller owns fail-closed startup. */
    public static byte[] load() throws IOException {
        return load(RESOURCE);
    }

    /**
     * The startup path: a control-plane that cannot serve its own panel does
     * not start — one ERROR line naming the resource, exit code 2.
     */
    public static byte[] loadOrFail(StartupFailures failures) {
        return loadOrFail(RESOURCE, failures);
    }

    /** Same contract as {@link #loadOrFail(StartupFailures)} for any resource. */
    static byte[] loadOrFail(String resource, StartupFailures failures) {
        try {
            return load(resource);
        } catch (IOException e) {
            throw failures.fail("panel asset missing from classpath: " + resource, e);
        }
    }

    private static byte[] load(String resource) throws IOException {
        try (InputStream in = PanelAsset.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IOException(resource + " is not on the classpath");
            }
            return in.readAllBytes();
        }
    }
}
