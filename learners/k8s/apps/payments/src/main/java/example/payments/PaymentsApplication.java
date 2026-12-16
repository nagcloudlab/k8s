package example.payments;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** payments: the front door of the lab stack. Saves a payment, then asks notify to send the SMS. */
@SpringBootApplication
public class PaymentsApplication {
  public static void main(String[] args) throws InterruptedException {
    // Simulate a slow start (on top of the JVM's own) to teach startup probes.
    long delay = Long.parseLong(System.getenv().getOrDefault("STARTUP_DELAY_SECONDS", "0"));
    if (delay > 0) {
      System.out.println("payments: simulating a slow start of " + delay + "s");
      Thread.sleep(delay * 1000);
    }
    SpringApplication.run(PaymentsApplication.class, args);
  }
}
