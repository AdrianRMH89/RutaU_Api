package com.rutau.agent;

import com.rutau.agent.dto.PendingAction;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

// US24 - Guarda la última acción preparada de cada usuario hasta que pulse Confirmar o Cancelar
@Component
public class PendingActionStore {

    private final Map<String, PendingAction> pending = new ConcurrentHashMap<>();

    public void save(String username, PendingAction action) {
        pending.put(username, action);
    }

    // Devuelve la acción y la quita (solo se puede ejecutar una vez)
    public PendingAction take(String username) {
        return pending.remove(username);
    }

    public void clear(String username) {
        pending.remove(username);
    }

    public boolean has(String username) {
        return pending.containsKey(username);
    }
}