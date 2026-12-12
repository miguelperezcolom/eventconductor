package io.mateu.workflow.analysis;

import io.mateu.workflow.analysis.EcFileKinds.Kind;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class EcFileKindsTest {

    @Test
    void newAndOldSuffixesDeclareTheirKind() {
        assertThat(EcFileKinds.declaredKind("order.ec.yaml")).contains(Kind.WORKFLOW);
        assertThat(EcFileKinds.declaredKind("order.ec.yml")).contains(Kind.WORKFLOW);
        assertThat(EcFileKinds.declaredKind("order.ec")).contains(Kind.WORKFLOW);
        assertThat(EcFileKinds.declaredKind("order.workflow.yaml")).contains(Kind.WORKFLOW);
        assertThat(EcFileKinds.declaredKind("charge.ectask.yaml")).contains(Kind.TASK);
        assertThat(EcFileKinds.declaredKind("charge.ectask")).contains(Kind.TASK);
        assertThat(EcFileKinds.declaredKind("Checkout.ECFORM.YML")).contains(Kind.FORM);
        assertThat(EcFileKinds.declaredKind("checkout.ecform")).contains(Kind.FORM);
        assertThat(EcFileKinds.declaredKind("slack.ecconnector.yaml")).contains(Kind.CONNECTOR);
        assertThat(EcFileKinds.declaredKind("slack.ecconnector")).contains(Kind.CONNECTOR);
        assertThat(EcFileKinds.declaredKind("pricing.ecrule.yaml")).contains(Kind.RULE);
    }

    @Test
    void plainFilesDeclareNothing() {
        assertThat(EcFileKinds.declaredKind("order.yaml")).isEmpty();
        assertThat(EcFileKinds.declaredKind("order.json")).isEmpty();
        assertThat(EcFileKinds.declaredKind("spec.yaml")).isEmpty();
        assertThat(EcFileKinds.declaredKind("a.spec")).isEmpty();
        assertThat(EcFileKinds.declaredKind(".ec")).isEmpty();
        assertThat(EcFileKinds.declaredKind(null)).isEmpty();
    }

    @Test
    void anImporterSkipsOnlyFilesThatSayTheyAreSomethingElse() {
        assertThat(EcFileKinds.declaresOtherKind("charge.ectask.yaml", Kind.WORKFLOW)).isTrue();
        assertThat(EcFileKinds.declaresOtherKind("checkout.ecform.yaml", Kind.WORKFLOW)).isTrue();
        assertThat(EcFileKinds.declaresOtherKind("order.ec.yaml", Kind.WORKFLOW)).isFalse();
        assertThat(EcFileKinds.declaresOtherKind("order.yaml", Kind.WORKFLOW)).isFalse();
        assertThat(EcFileKinds.declaresOtherKind("order.ec.yaml", Kind.TASK)).isTrue();
        assertThat(EcFileKinds.declaresOtherKind("charge.ectask.yaml", Kind.TASK)).isFalse();
    }

    @Test
    void baseNameStripsTheWholeSuffix() {
        assertThat(EcFileKinds.baseName("charge.ectask.yaml")).isEqualTo("charge");
        assertThat(EcFileKinds.baseName("charge.ectask")).isEqualTo("charge");
        assertThat(EcFileKinds.baseName("order.workflow.yml")).isEqualTo("order");
        assertThat(EcFileKinds.baseName("slack.ecconnector.yaml")).isEqualTo("slack");
        assertThat(EcFileKinds.baseName("plain.yaml")).isEqualTo("plain");
        assertThat(EcFileKinds.baseName("README.md")).isEqualTo("README.md");
    }

    @Test
    void newFilesUseTheYamlSuffix() {
        assertThat(Kind.TASK.preferredSuffix()).isEqualTo(".ectask.yaml");
        assertThat(Kind.FORM.preferredSuffix()).isEqualTo(".ecform.yaml");
        assertThat(Kind.CONNECTOR.preferredSuffix()).isEqualTo(".ecconnector.yaml");
        assertThat(Kind.WORKFLOW.preferredSuffix()).isEqualTo(".ec.yaml");
    }
}
