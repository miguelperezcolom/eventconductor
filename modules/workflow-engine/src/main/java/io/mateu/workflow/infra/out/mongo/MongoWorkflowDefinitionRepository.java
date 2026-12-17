package io.mateu.workflow.infra.out.mongo;

import io.mateu.core.infra.JsonSerializer;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.infra.out.classpath.ClasspathWorkflowDefinitionRepository;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Workflow definitions in Mongo mode: the classpath's, read at every start as in memory mode, plus every
 * definition saved since — deployed through the API or the editor, imported from git or a directory — kept in
 * {@code ec_workflow_definition} and put back at startup. A kept definition replaces the classpath's copy of
 * the same id only when it is a later version; a definition deleted through the engine is gone from the
 * collection (one that is also a classpath file comes back with the file, as in memory mode).
 */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
@Slf4j
public class MongoWorkflowDefinitionRepository extends ClasspathWorkflowDefinitionRepository {

    static final String COLLECTION = "ec_workflow_definition";

    final MongoTemplate mongo;

    public MongoWorkflowDefinitionRepository(io.mateu.workflow.application.services.TaskReferenceResolver taskReferenceResolver,
                                             io.mateu.workflow.crypto.VariableEncryption encryption,
                                             ObjectProvider<io.mateu.workflow.application.out.WorkflowAgentCatalogue> agentCatalogue,
                                             MongoTemplate mongo) {
        super(taskReferenceResolver, encryption, agentCatalogue);
        this.mongo = mongo;
    }

    @PostConstruct
    void restoreKept() {
        for (var document : mongo.findAll(Document.class, COLLECTION)) {
            try {
                restore(JsonSerializer.pojoFromJson(document.getString(MongoDocuments.JSON), WorkflowDefinition.class));
            } catch (Exception e) {
                log.error("Could not read the kept workflow definition {}", document.get("_id"), e);
            }
        }
    }

    @Override
    public String save(WorkflowDefinition def) {
        var id = super.save(def);
        mongo.save(new Document("_id", def.id()).append(MongoDocuments.JSON, JsonSerializer.toJson(def))
                .append("version", def.version()), COLLECTION);
        return id;
    }

    @Override
    public void deleteAllById(List<String> ids) {
        mongo.remove(Query.query(Criteria.where("_id").in(ids)), COLLECTION);
        super.deleteAllById(ids);
    }
}
