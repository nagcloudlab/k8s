package example.payments;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;

@RestController
public class PaymentsController {
  private final String version = System.getenv().getOrDefault("APP_VERSION", "dev");
  private final String notifyUrl = System.getenv().getOrDefault("NOTIFY_URL", "http://notify:8080");
  private final PaymentStore store;
  private final RestClient http = RestClient.create();
  private final List<byte[]> leak = new ArrayList<>();
  private volatile boolean unready = false;

  public PaymentsController(PaymentStore store) { this.store = store; }

  private Map<String, Object> who() {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("service", "payments");
    m.put("version", version);
    try { m.put("pod", InetAddress.getLocalHost().getHostName()); } catch (Exception e) { m.put("pod", "unknown"); }
    return m;
  }

  @GetMapping("/")
  public Map<String, Object> home() {
    Map<String, Object> m = who();
    m.put("store", store.mode());
    m.put("notifyUrl", notifyUrl);
    return m;
  }

  /** Liveness: the process answers. Never checks dependencies. */
  @GetMapping("/health")
  public Map<String, Object> health() { return Map.of("status", "UP"); }

  /** Readiness: can take traffic now (store usable, not switched off). */
  @GetMapping("/ready")
  public ResponseEntity<Map<String, Object>> ready() {
    boolean ok = !unready && store.usable();
    return ResponseEntity.status(ok ? 200 : 503).body(Map.of("ready", ok, "store", store.mode()));
  }

  /** Save a payment, then ask notify to send the SMS. The payment is kept even if notify is down. */
  @PostMapping("/payments")
  public Map<String, Object> pay(@RequestBody Map<String, Object> in) throws Exception {
    String to = String.valueOf(in.getOrDefault("to", "ACC-1001"));
    double amount = Double.parseDouble(String.valueOf(in.getOrDefault("amount", "100")));
    Map<String, Object> out = who();
    out.put("payment", store.save(to, amount));
    try {
      Map<?, ?> reply = http.post().uri(notifyUrl + "/send")
          .body(Map.of("to", to, "text", "Payment of " + amount + " received")).retrieve().body(Map.class);
      out.put("notified", true);
      out.put("notifyPod", reply == null ? null : reply.get("pod"));
    } catch (Exception e) {
      out.put("notified", false);
      out.put("notifyError", e.getClass().getSimpleName() + ": " + e.getMessage());
    }
    return out;
  }

  @GetMapping("/payments")
  public List<Map<String, Object>> list() throws Exception { return store.recent(); }

  /** Holds on to more memory on each call: for OOMKilled demos. */
  @PostMapping("/admin/leak")
  public Map<String, Object> leak(@RequestParam(defaultValue = "50") int mb) {
    leak.add(new byte[mb * 1024 * 1024]);
    Map<String, Object> m = who();
    m.put("heldMb", leak.size() * mb);
    m.put("maxHeapMb", Runtime.getRuntime().maxMemory() / 1024 / 1024);
    return m;
  }

  /** Burns one CPU core for some seconds: for throttling and autoscaling demos. */
  @PostMapping("/admin/cpu")
  public Map<String, Object> cpu(@RequestParam(defaultValue = "30") int seconds) {
    long end = System.currentTimeMillis() + seconds * 1000L;
    double x = 0;
    while (System.currentTimeMillis() < end) { x += Math.sqrt(System.nanoTime()); }
    Map<String, Object> m = who();
    m.put("burnedSeconds", seconds);
    m.put("ignore", x > 0);
    return m;
  }

  @PostMapping("/admin/unready")
  public Map<String, Object> makeUnready() { unready = true; return who(); }

  @PostMapping("/admin/ready")
  public Map<String, Object> makeReady() { unready = false; return who(); }
}
