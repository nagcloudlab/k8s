package io.ilabx.operator;

import io.vertx.core.Vertx;

public final class Main {
    public static void main(String[] args) {
        String namespace = System.getenv().getOrDefault("WATCH_NAMESPACE", "kafka-demo");
        Vertx vertx = Vertx.vertx();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                vertx.close().toCompletionStage().toCompletableFuture().join();
            } catch (Exception e) {
                System.err.println("Shutdown: " + e.getMessage());
            }
        }));
        vertx.deployVerticle(new KafkaOperatorVerticle(namespace))
            .onFailure(error -> {
                error.printStackTrace();
                vertx.close();
            });
    }
}
