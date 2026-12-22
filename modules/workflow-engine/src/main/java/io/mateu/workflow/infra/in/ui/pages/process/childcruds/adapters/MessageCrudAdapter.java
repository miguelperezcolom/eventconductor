package io.mateu.workflow.infra.in.ui.pages.process.childcruds.adapters;



import io.mateu.uidl.interfaces.CrudStore;
import io.mateu.workflow.infra.in.ui.pages.process.childcruds.Message;
import io.mateu.workflow.infra.out.persistence.LogMessageEntityRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;

@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "jpa")
@Service
@RequiredArgsConstructor
public class MessageCrudAdapter  {

    final LogMessageEntityRepository repository;
    private String processId;

    public MessageCrudAdapter withProcessId(String processId) {
        this.processId = processId;
        return this;
    }

    public CrudStore<Message> repository() {
        return new CrudStore<Message>() {
            @Override
            public Optional<Message> findById(String id) {
                throw new UnsupportedOperationException();
            }

            @Override
            public String save(Message entity) {
                throw new UnsupportedOperationException();
            }

            @Override
            public List<Message> findAll() {
                return repository.findAllByProcessId(processId).stream()
                        .filter(entity -> !io.mateu.workflow.dtos.MessageType.isError(entity.getMessageType()))
                        .map(entity -> new Message(processId, entity.getId(), io.mateu.workflow.infra.in.ui.pages.process.childcruds.Step.format(entity.getTimestamp()), entity.getMessage()))
                        .toList();
            }

            @Override
            public void deleteAllById(List<String> selectedIds) {
                throw new UnsupportedOperationException();
            }
        };
    }

}
