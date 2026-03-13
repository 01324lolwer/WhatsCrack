import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.Consumer;

public class ChatConnection {

    private final String host;
    private final int    port;

    private Runnable          onReady;
    private Consumer<String>  onLine;
    private final Consumer<String>  onClosed;
    private final Consumer<String>  onError;

    private Socket       socket;
    private BufferedReader in;
    private PrintWriter  out;
    private final ExecutorService ioThread = Executors.newSingleThreadExecutor();
    private volatile boolean running = false;

    private static final int CHUNK_SIZE = 200_000;

    public ChatConnection(String host, int port, String name,
                          Runnable onReady,
                          Consumer<String> onLine,
                          Consumer<String> onClosed,
                          Consumer<String> onError) {
        this.host     = host;
        this.onReady  = onReady;
        this.onLine   = onLine;
        this.onClosed = onClosed;
        this.onError  = onError;
        this.port     = port;
    }

    /** Replace the line handler mid-session (e.g. after auth → room phase). */
    public void setOnLine(Consumer<String> handler) {
        this.onLine = handler;
    }

    public void open() {
        ioThread.execute(() -> {
            try {
                socket  = new Socket(host, port);
                in      = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                out     = new PrintWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);
                running = true;

                if (onReady != null) onReady.run();

                String line;
                while (running && (line = in.readLine()) != null) {
                    if (onLine != null) onLine.accept(line);
                }
            } catch (IOException e) {
                if (onError != null) onError.accept(e.getMessage());
            } finally {
                running = false;
                try { if (socket != null) socket.close(); } catch (IOException ignored) {}
                if (onClosed != null) onClosed.accept(null);
            }
        });
    }

    public void send(String text) {
        if (out != null) out.println(text);
    }

    public void sendImage(File file) {
        if (out == null || file == null) return;
        try {
            byte[] bytes = Files.readAllBytes(file.toPath());
            String b64   = Base64.getEncoder().encodeToString(bytes);
            String id    = UUID.randomUUID().toString();

            out.println("::IBEGIN::" + file.getName() + "::" + b64.length() + "::" + id);
            int seq = 0;
            for (int i = 0; i < b64.length(); i += CHUNK_SIZE) {
                out.println("::ICHUNK::" + id + "::" + seq + "::" +
                        b64.substring(i, Math.min(i + CHUNK_SIZE, b64.length())));
                seq++;
            }
            out.println("::IEND::" + id);
        } catch (IOException e) {
            if (onError != null) onError.accept("Bild senden fehlgeschlagen: " + e.getMessage());
        }
    }

    public void close() {
        running = false;
        try { if (socket != null) socket.close(); } catch (IOException ignored) {}
        ioThread.shutdownNow();
    }
}
