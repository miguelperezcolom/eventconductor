package io.mateu.workflow.worker.mail;

import io.mateu.workflow.worker.api.TaskRegistration;
import io.mateu.workflow.worker.files.FileLocations;
import io.mateu.workflow.worker.files.FilesWorkerProperties;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mail.javamail.JavaMailSender;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Serves each template under {@code workflow.mail.templates} as task {@code mail-<name>@1}: one
 * {@link TaskRegistration} bean per template, collected by the worker transport on the classpath. The
 * sender is Spring Boot's {@link JavaMailSender} ({@code spring.mail.*}); a template configured without
 * one fails the startup. No templates → nothing registered; {@code workflow.mail.enabled=false} leaves the
 * module out.
 */
@AutoConfiguration(afterName = "org.springframework.boot.mail.autoconfigure.MailSenderAutoConfiguration")
@ConditionalOnProperty(name = "workflow.mail.enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties({MailWorkerProperties.class, FilesWorkerProperties.class})
public class MailWorkerAutoConfiguration {

    /** The handlers, by template name. */
    public static final class MailTemplates {
        private final Map<String, SendMailHandler> handlers = new LinkedHashMap<>();
        private final MailWorkerProperties properties;

        public MailTemplates(MailWorkerProperties properties, JavaMailSender sender, FileLocations locations) {
            this.properties = properties;
            properties.getTemplates().forEach((name, template) -> {
                if (!name.matches("[a-z0-9][a-z0-9-]*")) {
                    throw new IllegalArgumentException("workflow.mail.templates." + name
                            + ": a template name is lower case letters, digits and '-' (it becomes task mail-" + name + "@1)");
                }
                if (sender == null) {
                    throw new IllegalArgumentException("workflow.mail.templates." + name
                            + " needs an SMTP server: set spring.mail.host");
                }
                handlers.put(name, new SendMailHandler(name, template, properties, sender, locations));
            });
        }

        public SendMailHandler handler(String name) {
            return handlers.get(name);
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        public TaskRegistration<Map<String, Object>, Map<String, Object>> registration(String name) {
            var handler = handlers.get(name);
            if (handler == null) {
                throw new IllegalArgumentException("no mail template '" + name + "'");
            }
            return new TaskRegistration<>("mail-" + name, 1, properties.getTopic(),
                    (Class<Map<String, Object>>) (Class) Map.class, (Class<Map<String, Object>>) (Class) Map.class, handler);
        }
    }

    @Bean
    @ConditionalOnMissingBean
    public MailTemplates mailTemplates(MailWorkerProperties properties, FilesWorkerProperties files,
                                       ObjectProvider<JavaMailSender> sender) {
        return new MailTemplates(properties, sender.getIfAvailable(), new FileLocations(files.getLocations()));
    }

    /** One task registration per configured template, named {@code mailTemplate.<name>}. */
    @Bean
    public static BeanDefinitionRegistryPostProcessor mailTemplateTaskRegistrations(Environment environment) {
        return registry -> {
            var templates = Binder.get(environment)
                    .bind("workflow.mail.templates", Bindable.mapOf(String.class, Object.class))
                    .orElse(Map.of());
            var factory = (BeanFactory) registry;
            for (var name : templates.keySet()) {
                ((BeanDefinitionRegistry) registry).registerBeanDefinition("mailTemplate." + name,
                        new RootBeanDefinition(TaskRegistration.class,
                                () -> factory.getBean(MailTemplates.class).registration(name)));
            }
        };
    }
}
