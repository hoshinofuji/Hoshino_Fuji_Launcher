import java.io.IOException;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

final class Accounts {
    final MicrosoftAuth auth = new MicrosoftAuth();
    final AccountStore store = new AccountStore();
    private final Map<String, MicrosoftAuth.Session> sessions = new HashMap<>();

    synchronized void save(MicrosoftAuth.Session session) throws IOException, InterruptedException {
        store.save(session);
        sessions.put(session.profile().id(), session);
    }

    synchronized MicrosoftAuth.Session session(MicrosoftAuth.Profile profile) throws IOException, InterruptedException {
        var current = sessions.get(profile.id());
        if (current != null && Instant.now().plusSeconds(120).isBefore(current.expires())) return current;
        var refreshed = auth.refresh(store.read(profile));
        if (!profile.id().equals(refreshed.profile().id()))
            throw new IOException("刷新后的玩家 UUID 与所选账户不符，请重新登录");
        save(refreshed);
        return refreshed;
    }

    synchronized void remove(MicrosoftAuth.Profile profile) throws IOException, InterruptedException {
        store.remove(profile);
        sessions.remove(profile.id());
    }
}
