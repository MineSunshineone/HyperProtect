package net.coreprotect.consumer;

import java.util.Objects;
import java.util.UUID;

import top.minesunshineone.hyperprotect.ingest.AuditEvent;

public final class ConsumerRecord implements BatchEntry {

    private volatile UUID storageToken;
    private final int id;
    private final AuditEvent event;
    private final Object[] legacy;
    private final String[] user;
    private final Object object;

    static ConsumerRecord capture(int id, AuditEvent event, String[] user, Object payload) {
        return new ConsumerRecord(null, id, Objects.requireNonNull(event), null, user, payload);
    }

    public ConsumerRecord(int id, Object[] data, String[] user, Object object) {
        this(null, id, null, data, user, object);
    }

    public ConsumerRecord(UUID storageToken, int id, Object[] data, String[] user, Object object) {
        this(Objects.requireNonNull(storageToken, "storageToken"), id, null, data, user, object);
    }

    private ConsumerRecord(UUID token, int id, AuditEvent event, Object[] legacy, String[] user, Object object) {
        this.storageToken = token;
        this.id = id;
        this.event = event;
        this.legacy = legacy;
        this.user = user;
        this.object = object;
    }

    @Override
    public UUID storageToken() {
        UUID token = this.storageToken;
        if (token == null) {
            token = UUID.randomUUID();
            this.storageToken = token;
        }
        return token;
    }

    public int id() {
        return id;
    }

    public Object[] data() {
        return event != null ? event.row(id) : legacy;
    }

    public String[] user() {
        return user;
    }

    public Object object() {
        return object;
    }

    public int action() {
        if (event != null) return event.action();
        if (legacy != null && legacy.length > 1 && legacy[1] instanceof Integer action) {
            return action;
        }
        return -1;
    }

    public String actor() {
        if (user != null && user.length > 0 && user[0] != null) {
            return user[0];
        }
        return "";
    }

    public boolean isMachineEvent() {
        String actor = actor();
        return !actor.isEmpty() && actor.charAt(0) == '#';
    }

    public ConsumerRecord withObject(Object nextObject) {
        if (Objects.equals(object, nextObject)) {
            return this;
        }
        return new ConsumerRecord(storageToken, id, event, legacy, user, nextObject);
    }
}
