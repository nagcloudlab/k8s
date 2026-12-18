package io.ilabx.operator;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import org.junit.jupiter.api.Test;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class KafkaBrokerReconcilerTest {
    private GenericKubernetesResource broker(String message, String uid) {
        var cr = new GenericKubernetesResource();
        cr.setApiVersion("ilabx.io/v1alpha1");
        cr.setKind("KafkaBroker");
        cr.setMetadata(new ObjectMetaBuilder().withName("broker-1")
            .withNamespace("kafka-demo").withUid(uid).build());
        cr.setAdditionalProperty("spec", Map.of("message", message));
        return cr;
    }

    @Test void desiredPodHasCorrectOwnerAndMockMessage() {
        var cr = broker("hello", "uid-1");
        var pod = KafkaBrokerReconciler.desiredPod(cr);
        assertEquals("broker-1", pod.getMetadata().getName());
        assertEquals("kafka-demo", pod.getMetadata().getNamespace());
        assertTrue(KafkaBrokerReconciler.ownedBy(pod, cr));
        assertEquals("hello", pod.getSpec().getContainers().getFirst().getEnv().getFirst().getValue());
        assertFalse(pod.getSpec().getAutomountServiceAccountToken());
        assertTrue(KafkaBrokerReconciler.matches(pod, cr));
    }

    @Test void changedMessageRequiresReplacement() {
        var cr = broker("before", "uid-1");
        var pod = KafkaBrokerReconciler.desiredPod(cr);
        assertFalse(KafkaBrokerReconciler.matches(pod, broker("after", "uid-1")));
    }

    @Test void differentCrUidDoesNotOwnPod() {
        var pod = KafkaBrokerReconciler.desiredPod(broker("hello", "uid-1"));
        assertFalse(KafkaBrokerReconciler.ownedBy(pod, broker("hello", "uid-2")));
    }

    @Test void changedImageIsDrift() {
        var cr = broker("hello", "uid-1");
        var pod = KafkaBrokerReconciler.desiredPod(cr);
        pod.getSpec().getContainers().getFirst().setImage("nginx:latest");
        assertFalse(KafkaBrokerReconciler.matches(pod, cr));
    }
}
