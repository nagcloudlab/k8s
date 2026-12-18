package io.ilabx.operator;

import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.vertx.core.AbstractVerticle;

/** The scheduler: triggers one reconciliation at a time every 3 seconds. */
public final class KafkaOperatorVerticle extends AbstractVerticle {
    private final String namespace;
    private KubernetesClient client;
    private KafkaBrokerReconciler reconciler;
    private long timer;
    private boolean busy;

    public KafkaOperatorVerticle(String namespace) {
        this.namespace = namespace;
    }

    @Override
    public void start() {
        client = new KubernetesClientBuilder().build();
        reconciler = new KafkaBrokerReconciler(client, namespace);
        System.out.println("Operator started; namespace=" + namespace + ", interval=3s");
        tick();
        timer = vertx.setPeriodic(3000, ignored -> tick());
    }

    private void tick() {
        if (busy) return;
        busy = true;

        // Fabric8 API calls are synchronous. Do not block the Vert.x event loop.
        vertx.executeBlocking(() -> {
            reconciler.reconcileAll();
            return null;
        }, true).onComplete(result -> {
            busy = false;
            if (result.failed()) {
                System.err.println("Reconciliation failed; will retry: " + result.cause());
            }
        });
    }

    @Override
    public void stop() {
        vertx.cancelTimer(timer);
        if (client != null) client.close();
    }
}
