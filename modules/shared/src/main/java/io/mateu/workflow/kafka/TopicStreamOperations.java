package io.mateu.workflow.kafka;

import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.cloud.stream.binder.BinderFactory;
import org.springframework.cloud.stream.binder.ExtendedPropertiesBinder;
import org.springframework.cloud.stream.binding.BindingService;
import org.springframework.cloud.stream.config.BindingServiceProperties;
import org.springframework.cloud.stream.function.StreamBridge;
import org.springframework.cloud.stream.function.StreamOperations;
import org.springframework.cloud.stream.messaging.DirectWithAttributesChannel;
import org.springframework.messaging.MessageChannel;
import org.springframework.util.MimeType;

/**
 * The {@link StreamBridge}, for topics that may be named like a bean of the application.
 *
 * <p>The bridge looks its binding name up among the beans before it creates a channel for it, expecting a
 * {@link MessageChannel}. A topic called {@code messages} or {@code orders} in an application with a page or a
 * service of that name could therefore never be sent to: {@code BeanNotOfRequiredTypeException}. Topics are named by
 * whoever writes a workflow, and beans by whoever writes the application.
 *
 * <p>Such a topic, and only such a topic, is sent through a channel of its own, under a name no bean has, with the
 * topic's own binding properties. It is registered as a bean so that the bridge uses it as it is: a channel the
 * bridge creates can be evicted from its cache together with its properties, destination included.
 */
public class TopicStreamOperations implements StreamOperations {

    static final String PREFIX = "eventconductor.topic.";

    private final StreamBridge bridge;
    private final ConfigurableListableBeanFactory beans;

    public TopicStreamOperations(StreamBridge bridge, ConfigurableListableBeanFactory beans) {
        this.bridge = bridge;
        this.beans = beans;
    }

    @Override
    public boolean send(String bindingName, Object data) {
        return bridge.send(channelFor(bindingName), data);
    }

    @Override
    public boolean send(String bindingName, Object data, MimeType outputContentType) {
        return bridge.send(channelFor(bindingName), data, outputContentType);
    }

    @Override
    public boolean send(String bindingName, String binderName, Object data) {
        return bridge.send(channelFor(bindingName), binderName, data);
    }

    @Override
    public boolean send(String bindingName, String binderName, Object data, MimeType outputContentType) {
        return bridge.send(channelFor(bindingName), binderName, data, outputContentType);
    }

    @Override
    public boolean sendToBinding(String bindingName, Object data) {
        return bridge.sendToBinding(existingChannelFor(bindingName), data);
    }

    @Override
    public boolean sendToBinding(String bindingName, Object data, MimeType outputContentType) {
        return bridge.sendToBinding(existingChannelFor(bindingName), data, outputContentType);
    }

    /** The bridge refuses a binding nobody declared; a bean of that name does not make it one. */
    private String existingChannelFor(String bindingName) {
        if (needsItsOwnChannel(bindingName)
                && !beans.getBean(BindingServiceProperties.class).getBindings().containsKey(bindingName)) {
            throw new IllegalArgumentException("There is no binding named '" + bindingName + "'.");
        }
        return channelFor(bindingName);
    }

    private boolean needsItsOwnChannel(String bindingName) {
        return beans.containsBean(bindingName) && !beans.isTypeMatch(bindingName, MessageChannel.class);
    }

    private String channelFor(String bindingName) {
        if (!needsItsOwnChannel(bindingName)) {
            return bindingName;
        }
        var name = PREFIX + bindingName;
        if (!beans.containsSingleton(name)) {
            bind(bindingName, name);
        }
        return name;
    }

    /**
     * The topic's settings of the binder's own (its retention, its compression…) as well: the binder keeps them by the
     * channel's name, and the first time it is asked for one it does not know it makes a default set for it.
     */
    private void copyBinderSettings(String bindingName, String name, String binderName) {
        var binders = beans.getBeanProvider(BinderFactory.class).getIfAvailable();
        if (binders != null && binders.getBinder(binderName, MessageChannel.class) instanceof ExtendedPropertiesBinder<?, ?, ?> binder) {
            BeanUtils.copyProperties(binder.getExtendedProducerProperties(bindingName),
                    binder.getExtendedProducerProperties(name));
        }
    }

    private synchronized void bind(String bindingName, String name) {
        if (beans.containsSingleton(name)) {
            return;
        }
        var properties = beans.getBean(BindingServiceProperties.class);
        properties.getBindings().put(name, properties.getBindingProperties(bindingName));
        copyBinderSettings(bindingName, name, properties.getBinder(bindingName));
        var channel = new DirectWithAttributesChannel();
        channel.setComponentName(name);
        channel.setBeanFactory(beans);
        beans.getBean(BindingService.class).bindProducer(channel, name);
        // Last: from here on other threads send through it.
        beans.registerSingleton(name, channel);
    }
}
