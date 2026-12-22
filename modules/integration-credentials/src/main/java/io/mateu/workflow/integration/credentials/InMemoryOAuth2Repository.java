package io.mateu.workflow.integration.credentials;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** OAuth2 apps and pending consent flows in the heap: gone with the process. The client secrets are still sealed. */
public final class InMemoryOAuth2Repository implements OAuth2Repository {

    private final Map<String, StoredApp> apps = new ConcurrentHashMap<>();
    private final Map<String, PendingAuthorization> authorizations = new ConcurrentHashMap<>();

    @Override
    public Optional<StoredApp> findApp(String name) {
        return Optional.ofNullable(apps.get(name));
    }

    @Override
    public List<OAuth2App> findAllApps() {
        return apps.values().stream().map(StoredApp::app).sorted(Comparator.comparing(OAuth2App::name)).toList();
    }

    @Override
    public boolean insertApp(StoredApp app) {
        return apps.putIfAbsent(app.app().name(), app) == null;
    }

    @Override
    public void updateApp(StoredApp app) {
        apps.put(app.app().name(), app);
    }

    @Override
    public void deleteApp(String name) {
        apps.remove(name);
    }

    @Override
    public void insertAuthorization(PendingAuthorization authorization) {
        authorizations.put(authorization.stateHash(), authorization);
    }

    @Override
    public Optional<PendingAuthorization> takeAuthorization(String stateHash) {
        return Optional.ofNullable(authorizations.remove(stateHash));
    }

    @Override
    public void purgeAuthorizations(Instant now) {
        authorizations.values().removeIf(pending -> pending.expiresAt().isBefore(now));
    }

    @Override
    public void discardAuthorizations(String app) {
        authorizations.values().removeIf(pending -> pending.app().equals(app));
    }
}
