package forge.gamemodes.net.rust;

import com.google.gson.JsonElement;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;

public final class RustClient implements AutoCloseable {

    private final Socket socket;
    private final BufferedReader reader;
    private final BufferedWriter writer;

    public RustClient(final InetSocketAddress address) throws IOException {
        Socket newSocket = new Socket();
        newSocket.connect(address);
        this.socket = newSocket;
        this.reader = new BufferedReader(new InputStreamReader(newSocket.getInputStream(), StandardCharsets.UTF_8));
        this.writer = new BufferedWriter(new OutputStreamWriter(newSocket.getOutputStream(), StandardCharsets.UTF_8));
    }

    RustClient(final Reader input, final Writer output) {
        this.socket = null;
        this.reader = new BufferedReader(input);
        this.writer = new BufferedWriter(output);
    }

    public void sendHello() {
        sendLine(RustJsonLines.helloLine());
    }

    public void sendStart(final long seed, final List<String> decks, final List<RustJsonLines.PlayerSpec> players) {
        sendLine(RustJsonLines.startLine(seed, decks, players));
    }

    public void sendAction(final JsonElement action) {
        sendLine(RustJsonLines.actionLine(action));
    }

    public RustJsonLines.RustLine readLine() {
        try {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.isBlank()) {
                    return RustJsonLines.decodeLine(line);
                }
            }
        } catch (IOException e) {
            throw RustProtocolException.wrap("read Rust JSONL line", e);
        }
        throw RustProtocolException.wrap("read Rust JSONL line", new IOException("Connection closed"));
    }

    private void sendLine(final String line) {
        try {
            writer.write(line);
            writer.newLine();
            writer.flush();
        } catch (IOException e) {
            throw RustProtocolException.wrap("write Rust JSONL line", e);
        }
    }

    @Override
    public void close() throws IOException {
        if (socket != null) {
            socket.close();
        }
        writer.close();
        reader.close();
    }
}
