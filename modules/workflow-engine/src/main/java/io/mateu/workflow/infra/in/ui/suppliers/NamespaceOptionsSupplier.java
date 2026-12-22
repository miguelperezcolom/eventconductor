package io.mateu.workflow.infra.in.ui.suppliers;

import io.mateu.uidl.data.ListingData;
import io.mateu.uidl.data.Option;
import io.mateu.uidl.data.Page;
import io.mateu.uidl.data.Pageable;
import io.mateu.uidl.interfaces.HttpRequest;
import io.mateu.uidl.interfaces.LookupOptionsSupplier;
import io.mateu.workflow.application.services.NamespaceAccess;
import io.mateu.workflow.security.CallerResolver;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** The namespaces the definitions declare and the caller sees, plus "-" for what has none, as lookup options. */
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Service
@RequiredArgsConstructor
public class NamespaceOptionsSupplier implements LookupOptionsSupplier {

    final NamespaceAccess namespaces;
    final ObjectProvider<CallerResolver> callerResolver;

    @Override
    public ListingData<Option> search(String fieldId, String searchText, Pageable pageable, HttpRequest httpRequest) {
        var resolver = callerResolver.getIfAvailable();
        var caller = resolver == null ? null : resolver.current();
        var needle = searchText == null ? "" : searchText.toLowerCase(Locale.ROOT);
        List<Option> all = new ArrayList<>();
        for (var ns : namespaces.namespaces(caller)) {
            if (needle.isEmpty() || ns.contains(needle)) all.add(new Option(ns, ns));
        }
        all.add(new Option(io.mateu.workflow.security.NamespacePolicy.NO_NAMESPACE, "(no namespace)"));
        return new ListingData<>(new Page<>(searchText, all.size(), 0, all.size(), all));
    }
}
