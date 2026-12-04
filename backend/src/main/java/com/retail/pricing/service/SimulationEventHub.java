package com.retail.pricing.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Fan-out of simulation progress over Server-Sent Events (FR-042, SEQ-03). Keeps the event history per run so a
 * reconnecting client can resume from Last-Event-ID. Single-node; a multi-pod deployment would back this with
 * Redis pub/sub.
 */
@Component
public class SimulationEventHub {

    private static final Logger log = LoggerFactory.getLogger(SimulationEventHub.class);

    private record Event(long id, String name, Object data) {}

    private final Map<String, List<SseEmitter>> emitters = new ConcurrentHashMap<>();
    private final Map<String, List<Event>> history = new ConcurrentHashMap<>();
    private final Map<String, Boolean> finished = new ConcurrentHashMap<>();

    public boolean knows(String simId) {
        return history.containsKey(simId);
    }

    public SseEmitter subscribe(String simId, Long lastEventId) {
        SseEmitter em = new SseEmitter(0L);
        List<Event> past;
        synchronized (this) {
            past = new ArrayList<>(history.getOrDefault(simId, List.of()));
            if (!Boolean.TRUE.equals(finished.get(simId))) {
                emitters.computeIfAbsent(simId, k -> new CopyOnWriteArrayList<>()).add(em);
                em.onCompletion(() -> remove(simId, em));
                em.onTimeout(() -> remove(simId, em));
                em.onError(e -> remove(simId, em));
            }
        }
        try {
            for (Event e : past) {
                if (lastEventId == null || e.id() > lastEventId) send(em, e);
            }
            if (Boolean.TRUE.equals(finished.get(simId))) em.complete();
        } catch (IOException e) {
            em.completeWithError(e);
        }
        return em;
    }

    /** Sends a single terminal event for runs that finished before this process started. */
    public SseEmitter replayTerminal(String name, Object data) {
        SseEmitter em = new SseEmitter(0L);
        try {
            send(em, new Event(1, name, data));
            em.complete();
        } catch (IOException e) {
            em.completeWithError(e);
        }
        return em;
    }

    public void publish(String simId, String name, Object data) {
        Event e;
        List<SseEmitter> targets;
        synchronized (this) {
            List<Event> h = history.computeIfAbsent(simId, k -> new CopyOnWriteArrayList<>());
            e = new Event(h.size() + 1, name, data);
            h.add(e);
            boolean terminal = "completed".equals(name) || "failed".equals(name);
            if (terminal) finished.put(simId, true);
            targets = new ArrayList<>(emitters.getOrDefault(simId, List.of()));
            if (terminal) emitters.remove(simId);
        }
        for (SseEmitter em : targets) {
            try {
                send(em, e);
                if (Boolean.TRUE.equals(finished.get(simId))) em.complete();
            } catch (Exception ex) {
                log.debug("SSE client for {} went away", simId);
                remove(simId, em);
            }
        }
    }

    private static void send(SseEmitter em, Event e) throws IOException {
        em.send(SseEmitter.event().id(String.valueOf(e.id())).name(e.name()).data(e.data()));
    }

    private void remove(String simId, SseEmitter em) {
        List<SseEmitter> l = emitters.get(simId);
        if (l != null) l.remove(em);
    }
}
