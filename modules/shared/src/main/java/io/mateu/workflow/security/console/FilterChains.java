package io.mateu.workflow.security.console;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.util.ClassUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Whether the application's Spring Security covers a request: one of its {@code SecurityFilterChain}s matches it.
 *
 * <p>That a chain exists is not enough. A chain with a {@code securityMatcher} is applied only to what it matches,
 * and Spring Security lets every other request through untouched: an application that protects {@code /private/**}
 * and says nothing of the engine's paths left them open while the engine counted them as protected.
 *
 * <p>Spring Security is not a dependency of the engine's modules, so its type is looked up by name and its one
 * method called by reflection.
 */
public final class FilterChains {

    private static final Logger log = LoggerFactory.getLogger(FilterChains.class);

    private FilterChains() {
    }

    /** {@link #cover} for the request this thread is serving; false when it is serving none. */
    public static boolean coverCurrentRequest(ListableBeanFactory beans, String securityFilterChainType) {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                && cover(beans, securityFilterChainType, attributes.getRequest());
    }

    /** Whether a bean of {@code securityFilterChainType} matches {@code request}. */
    public static boolean cover(ListableBeanFactory beans, String securityFilterChainType, HttpServletRequest request) {
        try {
            var type = ClassUtils.forName(securityFilterChainType, FilterChains.class.getClassLoader());
            var matches = type.getMethod("matches", HttpServletRequest.class);
            for (var name : beans.getBeanNamesForType(type, false, false)) {
                if (Boolean.TRUE.equals(matches.invoke(beans.getBean(name), request))) {
                    return true;
                }
            }
            return false;
        } catch (ClassNotFoundException | LinkageError noSpringSecurity) {
            return false;
        } catch (ReflectiveOperationException e) {
            log.warn("Could not tell whether a Spring Security filter chain covers the request; taken as not covered", e);
            return false;
        }
    }
}
