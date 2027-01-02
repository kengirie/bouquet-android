import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Prints the stored events a Nostr relay has for some filters, as the relay
 * sends them: ["EVENT", "q", {...}]. Fails if the relay does not answer fully.
 *
 * Usage: java scripts/NostrQuery.java <relay> <filter>...
 */
class NostrQuery implements WebSocket.Listener {
    private static final Pattern TYPE = Pattern.compile("\\s*\\[\\s*\"(\\w+)\"");

    private final StringBuilder message = new StringBuilder();
    private final CompletableFuture<Void> end = new CompletableFuture<>();

    public static void main(String[] args) {
        var query = new NostrQuery();
        try {
            var socket = HttpClient.newHttpClient().newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .buildAsync(URI.create(args[0]), query)
                .get(20, TimeUnit.SECONDS);
            var filters = String.join(",", Arrays.copyOfRange(args, 1, args.length));
            socket.sendText("[\"REQ\",\"q\"," + filters + "]", true);
            query.end.get(20, TimeUnit.SECONDS);
        } catch (Exception e) {
            System.err.println("No full answer from " + args[0] + ": " + e);
            System.exit(1);
        }
        System.exit(0);
    }

    @Override
    public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
        message.append(data);
        if (last) {
            var text = message.toString();
            message.setLength(0);
            var type = TYPE.matcher(text);
            switch (type.lookingAt() ? type.group(1) : "") {
                case "EVENT" -> System.out.println(text);
                case "EOSE" -> end.complete(null);
                case "CLOSED" -> end.completeExceptionally(new IllegalStateException(text));
                default -> System.err.println(text);
            }
        }
        socket.request(1);
        return null;
    }

    @Override
    public CompletionStage<?> onClose(WebSocket socket, int code, String reason) {
        end.completeExceptionally(new IllegalStateException("closed: " + code + " " + reason));
        return null;
    }

    @Override
    public void onError(WebSocket socket, Throwable error) {
        end.completeExceptionally(error);
    }
}
