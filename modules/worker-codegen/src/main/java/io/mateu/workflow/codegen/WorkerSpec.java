package io.mateu.workflow.codegen;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * What to generate a worker project from: one task contract and a target.
 *
 * @param target         what to generate
 * @param contract       the parsed task contract
 * @param contractSource the contract file's text, copied into the project as it is; null writes it from
 *                       {@code contract}
 * @param groupId        Maven groupId of a Java project; null means {@code com.example}
 * @param artifactId     the project's name (Maven artifactId, Python distribution, npm package); null means
 *                       {@code <id>-worker}
 * @param basePackage    Java package of the developer's code; null means {@code com.example.<group>}
 * @param ecVersion      the EventConductor version a Java project depends on (parents, worker-api,
 *                       workflow-test); null means {@code 1.0-SNAPSHOT}
 * @param sdkDependency  how a Python or TypeScript project depends on its SDK: a version range, or a path
 *                       ({@code file:../sdk} for npm, a directory for pip); null means the published SDK
 * @param workflowSource an optional workflow that uses the task, copied as the project's test fixture
 *                       (Spring targets run it with the test kit) and to try the worker against the local
 *                       engine; null leaves it out
 * @param workflowFile   that workflow's file name ({@code book-a-room.ec.yaml}); null with no workflow
 */
public record WorkerSpec(
        WorkerTarget target,
        JsonNode contract,
        String contractSource,
        String groupId,
        String artifactId,
        String basePackage,
        String ecVersion,
        String sdkDependency,
        String workflowSource,
        String workflowFile) {

    public static WorkerSpec of(WorkerTarget target, JsonNode contract) {
        return new WorkerSpec(target, contract, null, null, null, null, null, null, null, null);
    }

    public String id() {
        return contract.get("id").asText();
    }

    public int version() {
        return contract.path("version").asInt(1);
    }

    public String group() {
        return contract.hasNonNull("group") ? contract.get("group").asText() : id();
    }

    public String topic() {
        return contract.hasNonNull("topic") ? contract.get("topic").asText() : id();
    }

    public String groupIdOrDefault() {
        return blank(groupId) ? "com.example" : groupId;
    }

    public String artifactIdOrDefault() {
        return blank(artifactId) ? id() + "-worker" : artifactId;
    }

    public String basePackageOrDefault() {
        return blank(basePackage) ? "com.example." + Names.groupPackage(group()) : basePackage;
    }

    public String ecVersionOrDefault() {
        return blank(ecVersion) ? "1.0-SNAPSHOT" : ecVersion;
    }

    /** {@code reservar-habitacion.ectask.yaml}: the name the contract is copied under. */
    public String contractFileName() {
        return id() + ".ectask.yaml";
    }

    public WorkerSpec withTarget(WorkerTarget other) {
        return new WorkerSpec(other, contract, contractSource, groupId, artifactId, basePackage, ecVersion,
                sdkDependency, workflowSource, workflowFile);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
