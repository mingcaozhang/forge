package forge.gamemodes.net.rust;

import java.io.IOException;

public final class RustProtocolException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private RustProtocolException(final String message, final Throwable cause) {
        super(message, cause);
    }

    public static RustProtocolException wrap(final String context, final IOException cause) {
        return new RustProtocolException(context + ": " + cause.getMessage(), cause);
    }

    public static RustProtocolException invalidLine(final String line) {
        return new RustProtocolException("Invalid Rust JSONL line: " + line, null);
    }
}
