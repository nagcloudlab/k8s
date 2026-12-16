package example.payments;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Keeps payments in memory, or in PostgreSQL when DB_URL is set (plain JDBC, so no database is needed by default). */
@Component
public class PaymentStore {
  private final String url = System.getenv("DB_URL");          // e.g. jdbc:postgresql://payments-db:5432/payments
  private final String user = System.getenv().getOrDefault("DB_USER", "payments");
  private final String password = System.getenv().getOrDefault("DB_PASSWORD", "");
  private final List<Map<String, Object>> memory = Collections.synchronizedList(new ArrayList<>());

  public String mode() { return url == null ? "memory" : "postgres"; }

  private Connection connect() throws Exception {
    Connection c = DriverManager.getConnection(url, user, password);
    try (Statement s = c.createStatement()) {
      s.execute("CREATE TABLE IF NOT EXISTS payments (id SERIAL PRIMARY KEY, to_account TEXT, amount NUMERIC, created TIMESTAMP DEFAULT now())");
    }
    return c;
  }

  public Map<String, Object> save(String to, double amount) throws Exception {
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("to", to);
    p.put("amount", amount);
    if (url == null) {
      p.put("id", memory.size() + 1);
      memory.add(p);
      return p;
    }
    try (Connection c = connect(); PreparedStatement ps = c.prepareStatement("INSERT INTO payments (to_account, amount) VALUES (?, ?) RETURNING id")) {
      ps.setString(1, to);
      ps.setDouble(2, amount);
      try (ResultSet rs = ps.executeQuery()) { rs.next(); p.put("id", rs.getInt(1)); }
    }
    return p;
  }

  public List<Map<String, Object>> recent() throws Exception {
    if (url == null) {
      synchronized (memory) { return new ArrayList<>(memory.subList(Math.max(0, memory.size() - 20), memory.size())); }
    }
    List<Map<String, Object>> out = new ArrayList<>();
    try (Connection c = connect(); Statement s = c.createStatement();
         ResultSet rs = s.executeQuery("SELECT id, to_account, amount FROM payments ORDER BY id DESC LIMIT 20")) {
      while (rs.next()) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("id", rs.getInt(1)); p.put("to", rs.getString(2)); p.put("amount", rs.getDouble(3));
        out.add(p);
      }
    }
    return out;
  }

  /** True when the store can be used: always for memory, a quick connection test for PostgreSQL. */
  public boolean usable() {
    if (url == null) return true;
    try (Connection c = DriverManager.getConnection(url, user, password)) { return c.isValid(2); } catch (Exception e) { return false; }
  }
}
