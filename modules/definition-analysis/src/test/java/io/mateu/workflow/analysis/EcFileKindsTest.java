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
        assertThat(EcFileKinds.declaredKind("charge.task.yaml")).contains(Kind.TASK);
        assertThat(EcFileKinds.declaredKind("charge.ectask")).contains(Kind.TASK);
        assertThat(EcFileKinds.declaredKind("Checkout.FORM.YML")).contains(Kind.FORM);
        assertThat(EcFileKinds.declaredKind("checkout.ecform")).contains(Kind.FORM);
        assertThat(EcFileKinds.declaredKind("slack.connector.yaml")).contains(Kind.CONNECTOR);
        assertThat(EcFileKinds.declaredKind("slack.ecconnector")).contains(Kind.CONNECTOR);
        assertThat(EcFileKinds.declaredKind("pricing.rule.yaml")).contains(Kind.RULE);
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
        assertThat(EcFileKinds.declaresOtherKind("charge.task.yaml", Kind.WORKFLOW)).isTrue();
        assertThat(EcFileKinds.declaresOtherKind("checkout.form.yaml", Kind.WORKFLOW)).isTrue();
        assertThat(EcFileKinds.declaresOtherKind("order.ec.yaml", Kind.WORKFLOW)).isFalse();
        assertThat(EcFileKinds.declaresOtherKind("order.yaml", Kind.WORKFLOW)).isFalse();
        assertThat(EcFileKinds.declaresOtherKind("order.ec.yaml", Kind.TASK)).isTrue();
        assertThat(EcFileKinds.declaresOtherKind("charge.task.yaml", Kind.TASK)).isFalse();
    }

    @Test
    void baseNameStripsTheWholeSuffix() {
        assertThat(EcFileKinds.baseName("charge.task.yaml")).isEqualTo("charge");
        assertThat(EcFileKinds.baseName("charge.ectask")).isEqualTo("charge");
        assertThat(EcFileKinds.baseName("order.workflow.yml")).isEqualTo("order");
        assertThat(EcFileKinds.baseName("slack.connector.yaml")).isEqualTo("slack");
        assertThat(EcFileKinds.baseName("plain.yaml")).isEqualTo("plain");
        assertThat(EcFileKinds.baseName("README.md")).isEqualTo("README.md");
    }

    @Test
    void newFilesUseTheYamlSuffix() {
        assertThat(Kind.TASK.preferredSuffix()).isEqualTo(".task.yaml");
        assertThat(Kind.FORM.preferredSuffix()).isEqualTo(".form.yaml");
        assertThat(Kind.CONNECTOR.preferredSuffix()).isEqualTo(".connector.yaml");
        assertThat(Kind.WORKFLOW.preferredSuffix()).isEqualTo(".ec.yaml");
    }
}
