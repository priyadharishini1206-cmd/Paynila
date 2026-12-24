import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Collectors;

/** PayNila: TEST MODE payment-link demo. No real money, no card data. */
public class PayNila {
    record Payment(String id, long paise, String note, String status, String method, long created) {
        String line() { return String.join("\t", id, "" + paise, note, status, method, "" + created); }
        String json() {
            return "{\"id\":\"" + id + "\",\"paise\":" + paise + ",\"note\":\"" + esc(note)
                + "\",\"status\":\"" + status + "\",\"method\":\"" + method + "\",\"created\":" + created + "}";
        }
        Payment with(String s, String m) { return new Payment(id, paise, note, s, m, created); }
    }

    static final Map<String, Payment> DB = new LinkedHashMap<>();
    static final Path FILE = Path.of("payments.tsv");
    static String auth; // expected Authorization header

    public static void main(String[] args) throws IOException {
        if (args.length != 1 || args[0].length() < 6) {
            System.out.println("Run like this: java PayNila yourpassword  (6+ characters)");
            return;
        }
        auth = "Basic " + Base64.getEncoder().encodeToString(("admin:" + args[0]).getBytes(StandardCharsets.UTF_8));
        load();
        // localhost only: test app, no HTTPS
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 8080), 0);
        server.createContext("/", PayNila::handle);
        server.start();
        System.out.println("PayNila (test mode): http://localhost:8080");
    }

    // Single-threaded executor (default), so DB needs no locking
    static void handle(HttpExchange x) throws IOException {
        try {
            String path = x.getRequestURI().getPath();
            boolean post = x.getRequestMethod().equals("POST");
            String query = x.getRequestURI().getQuery();
            // Customers may open one checkout and pay it; everything else is merchant only
            boolean open = (!post && path.equals("/") && query != null && query.startsWith("pay="))
                || (!post && path.equals("/api/payments") && query != null && query.startsWith("id="))
                || (post && path.equals("/api/pay"));
            if (!open && !auth.equals(x.getRequestHeaders().getFirst("Authorization"))) {
                x.getResponseHeaders().set("WWW-Authenticate", "Basic realm=\"PayNila\"");
                error(x, 401, "Login required");
            } else if (!post && path.equals("/")) {
                send(x, 200, "text/html", Files.readString(Path.of("web/index.html")));
            } else if (!post && path.equals("/api/payments")) {
                send(x, 200, "application/json",
                    DB.values().stream()
                        .filter(p -> query == null || query.equals("id=" + p.id))
                        .map(Payment::json).collect(Collectors.joining(",", "[", "]")));
            } else if (post && x.getRequestHeaders().getFirst("X-PayNila") == null) {
                error(x, 403, "Forbidden");  // blocks cross-site form posts
            } else if (post) {
                Map<String, String> f = form(x);
                Payment p;
                if (path.equals("/api/create")) {
                    long paise = new java.math.BigDecimal(f.getOrDefault("amount", ""))
                        .movePointRight(2).longValueExact();
                    if (paise < 100 || paise > 50_000_000) { error(x, 400, "Amount: 1 to 500000"); return; }
                    String note = f.getOrDefault("note", "").replaceAll("\\p{Cntrl}", " ").strip();
                    p = new Payment("pay_" + UUID.randomUUID().toString().substring(0, 8), paise,
                        note, "CREATED", "-", System.currentTimeMillis());
                } else {
                    Payment old = DB.get(f.get("id"));
                    if (old == null) { error(x, 404, "Payment not found"); return; }
                    String method = f.getOrDefault("method", "");
                    if (path.equals("/api/pay") && old.status.equals("CREATED")
                            && List.of("UPI", "CARD", "NETBANKING").contains(method)) {
                        p = old.with("fail".equals(f.get("result")) ? "FAILED" : "PAID", method);
                    } else if (path.equals("/api/refund") && old.status.equals("PAID")) {
                        p = old.with("REFUNDED", old.method);
                    } else { error(x, 409, "Action not allowed"); return; }
                }
                DB.put(p.id, p);
                save();
                send(x, 200, "application/json", p.json());
            } else error(x, 404, "Not found");
        } catch (NumberFormatException | ArithmeticException e) {
            error(x, 400, "Invalid amount");
        } finally { x.close(); }
    }

    static Map<String, String> form(HttpExchange x) throws IOException {
        Map<String, String> m = new HashMap<>();
        String body = new String(x.getRequestBody().readNBytes(4096), StandardCharsets.UTF_8);
        for (String pair : body.split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv.length == 2) m.put(kv[0], URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
        }
        return m;
    }

    static String esc(String s) { return s.replace("\\", "\\\\").replace("\"", "\\\""); }

    static void error(HttpExchange x, int code, String msg) throws IOException {
        send(x, code, "application/json", "{\"error\":\"" + msg + "\"}");
    }

    static void send(HttpExchange x, int code, String type, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
        x.sendResponseHeaders(code, b.length);
        x.getResponseBody().write(b);
    }

    static void load() throws IOException {
        if (!Files.exists(FILE)) return;
        for (String line : Files.readAllLines(FILE)) {
            String[] a = line.split("\t", -1);
            DB.put(a[0], new Payment(a[0], Long.parseLong(a[1]), a[2], a[3], a[4], Long.parseLong(a[5])));
        }
    }

    static void save() throws IOException {
        Files.write(FILE, DB.values().stream().map(Payment::line).toList());
    }
}