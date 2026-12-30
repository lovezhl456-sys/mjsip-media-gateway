package com.remond.speechgateway.direct;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.context.request.async.DeferredResult;
import org.springframework.web.server.ResponseStatusException;

/** 每个浏览器等待一次状态变化。只保留内部对象标识和应答，不保存请求或凭据。 */
final class StateWaiters<T> {
    private boolean closed;
    private final Map<String,Set<DeferredResult<T>>> waiting = new HashMap<>();

    synchronized DeferredResult<T> next(String id, T current) {
        if (closed) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        if (waiting.size() >= 64 && !waiting.containsKey(id)) throw full();
        var group = waiting.computeIfAbsent(id, ignored -> new LinkedHashSet<>());
        if (group.size() >= 4) throw full();
        var result = new DeferredResult<T>(10000L, current);
        result.onCompletion(() -> remove(id, result));
        group.add(result);
        return result;
    }

    private static ResponseStatusException full() {
        return new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
    }

    private synchronized void remove(String id, DeferredResult<T> result) {
        var group = waiting.get(id);
        if (group == null) return;
        group.remove(result);
        if (group.isEmpty()) waiting.remove(id);
    }

    void publish(String id, T next) {
        Set<DeferredResult<T>> group;
        synchronized (this) {
            group = waiting.remove(id);
        }
        if (group != null) group.forEach(result -> result.setResult(next));
    }

    void close() {
        Map<String,Set<DeferredResult<T>>> snapshot;
        synchronized (this) {
            closed = true;
            snapshot = Map.copyOf(waiting);
            waiting.clear();
        }
        snapshot.values().forEach(group -> group.forEach(result ->
                result.setErrorResult(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE))));
    }
}
