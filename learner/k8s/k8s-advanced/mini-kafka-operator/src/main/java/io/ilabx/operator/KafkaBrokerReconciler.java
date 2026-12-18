package io.ilabx.operator;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.OwnerReferenceBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;

import java.util.Map;
import java.util.Objects;

/** The controller logic: one KafkaBroker CR -> one directly owned mock Pod. */
public final class KafkaBrokerReconciler {

    static final ResourceDefinitionContext BROKERS = new ResourceDefinitionContext.Builder()
        .withGroup("ilabx.io")
        .withVersion("v1alpha1")
        .withKind("KafkaBroker")
        .withPlural("kafkabrokers")
        .withNamespaced(true)
        .build();

    static final String IMAGE = "busybox:1.36.1";
    static final String MESSAGE = "Mock Kafka broker is alive";
    static final String SCRIPT = "while true; do echo \"$BROKER_MESSAGE\"; sleep 5; done";

    private final KubernetesClient client;
    private final String namespace;

    public KafkaBrokerReconciler(KubernetesClient client, String namespace) {
        this.client = client;
        this.namespace = namespace;
    }

    public void reconcileAll() {
        // Read desired state: list the CRs in the namespace.
        var brokers = client.genericKubernetesResources(BROKERS).inNamespace(namespace);
        for (var broker : brokers.list().getItems()) {
            // One broken resource should not stop other resources from being reconciled.
            try {
                reconcile(broker);
            } catch (Exception e) {
                System.err.println("Broker " + broker.getMetadata().getName()
                        + ": " + e + "; retry on next cycle");
            }
        }
    }

    void reconcile(GenericKubernetesResource broker) {
        var metadata = broker.getMetadata();
        if (metadata.getDeletionTimestamp() != null) return;

        String name = metadata.getName();
        var pods = client.pods().inNamespace(namespace);
        // Read actual state.
        Pod actual = pods.withName(name).get();

        if (actual == null) {
            // Missing Pod: create it. Same code handles initial provisioning and recovery.
            System.out.println("[CREATE] " + name);
            pods.resource(desiredPod(broker)).create();
            status(broker, "Pending", false);
            return;
        }

        // Never adopt, delete or overwrite a Pod owned by somebody else.
        if (!ownedBy(actual, broker)) {
            status(broker, "Conflict", false);
            return;
        }

        if (actual.getMetadata().getDeletionTimestamp() != null) {
            status(broker, "Pending", false);
            return;
        }

        // Pod environment/command is immutable: replace the Pod if those settings drift.
        if (!matches(actual, broker)
                || (actual.getStatus() != null && "Failed".equals(actual.getStatus().getPhase()))) {
            System.out.println("[REPLACE] " + name);
            pods.withName(name).delete();
            status(broker, "Replacing", false);
            // The next cycle will create the replacement after deletion finishes.
            return;
        }

        // Nothing to change: report actual readiness, not just existence.
        boolean ready = actual.getStatus() != null
            && actual.getStatus().getConditions() != null
            && actual.getStatus().getConditions().stream().anyMatch(
                c -> "Ready".equals(c.getType()) && "True".equals(c.getStatus()));
        status(broker, ready ? "Ready" : "Pending", ready);
    }

    static Pod desiredPod(GenericKubernetesResource broker) {
        var m = broker.getMetadata();
        return new PodBuilder()
            .withNewMetadata()
                .withName(m.getName())
                .withNamespace(m.getNamespace())
                .addToLabels("app", "mock-kafka-broker")
                .addToOwnerReferences(new OwnerReferenceBuilder()
                    .withApiVersion(broker.getApiVersion())
                    .withKind(broker.getKind())
                    .withName(m.getName())
                    .withUid(m.getUid())
                    .withController(true)
                    .withBlockOwnerDeletion(false)
                    .build())
            .endMetadata()
            .withNewSpec()
                .withRestartPolicy("Always")
                .withTerminationGracePeriodSeconds(1L)
                .withAutomountServiceAccountToken(false)
                .addNewContainer()
                    .withName("broker")
                    .withImage(IMAGE)
                    .withImagePullPolicy("IfNotPresent")
                    .withCommand("sh", "-c")
                    .withArgs(SCRIPT)
                    .addNewEnv().withName("BROKER_MESSAGE").withValue(message(broker)).endEnv()
                .endContainer()
            .endSpec()
            .build();
    }

    static String message(GenericKubernetesResource broker) {
        Object spec = broker.getAdditionalProperties().get("spec");
        if (spec instanceof Map<?, ?> map && map.get("message") instanceof String value) {
            return value;
        }
        return MESSAGE;
    }

    static boolean ownedBy(Pod pod, GenericKubernetesResource broker) {
        var owners = pod.getMetadata().getOwnerReferences();
        return owners != null && owners.stream().anyMatch(o ->
            Objects.equals(o.getUid(), broker.getMetadata().getUid())
                && Objects.equals(o.getKind(), broker.getKind())
                && Objects.equals(o.getApiVersion(), broker.getApiVersion())
                && Boolean.TRUE.equals(o.getController()));
    }

    static boolean matches(Pod pod, GenericKubernetesResource broker) {
        if (pod.getSpec() == null || pod.getSpec().getContainers().size() != 1) return false;
        var actual = pod.getSpec().getContainers().getFirst();
        var expected = desiredPod(broker).getSpec().getContainers().getFirst();
        return Objects.equals(actual.getName(), expected.getName())
            && Objects.equals(actual.getImage(), expected.getImage())
            && Objects.equals(actual.getCommand(), expected.getCommand())
            && Objects.equals(actual.getArgs(), expected.getArgs())
            && actual.getEnv() != null && actual.getEnv().stream().anyMatch(e ->
                "BROKER_MESSAGE".equals(e.getName()) && Objects.equals(e.getValue(), message(broker)));
    }

    private void status(GenericKubernetesResource broker, String phase, boolean ready) {
        String name = broker.getMetadata().getName();
        // Skip identical writes so reconciliation is idempotent.
        var desired = Map.of("phase", phase, "ready", ready, "podName", name);
        if (desired.equals(broker.getAdditionalProperties().get("status"))) return;

        broker.setAdditionalProperty("status", desired);
        client.genericKubernetesResources(BROKERS).inNamespace(namespace)
            .resource(broker).updateStatus();
        System.out.println("[STATUS] " + name + " -> " + phase);
    }
}
