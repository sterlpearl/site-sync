// A stand-in for a Microsoft Teams webhook in compose (SPEC 6.5): POST /hook records the body and
// answers 202; GET /received returns everything recorded as a JSON array (the last 1,000).
// scripts/drill-alerts.sh reads it to check that alert cards arrive. Runs with `java WebhookSink.java`.
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;

public class WebhookSink {
    private static final Deque<String> received = new ArrayDeque<>();

    public static void main(String[] args) throws Exception {
        var server = HttpServer.create(new InetSocketAddress(8090), 0);
        server.createContext("/hook", exchange -> {
            var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            synchronized (received) {
                received.addLast(body);
                if (received.size() > 1000) received.removeFirst();
            }
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
        });
        server.createContext("/received", exchange -> {
            String json;
            synchronized (received) {
                json = "[" + String.join(",", received) + "]";
            }
            var bytes = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        System.out.println("webhook-sink listening on 8090");
    }
}
