package com.rutau.agent;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Component;

import java.text.Normalizer;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

// Idioma de respuesta del agente: se detecta en cada mensaje (por voz o texto) y se recuerda por usuario,
// así el botón Confirmar (que no trae texto) responde en el mismo idioma de la conversación.
@Slf4j
@Component
public class ReplyLanguage {

    private static final Set<String> EN = Set.of("the", "an", "to", "at", "with", "for", "from", "is", "are", "i",
            "my", "you", "yes", "please", "trip", "trips", "seat", "seats", "each", "tomorrow", "today", "publish",
            "confirm", "cancel", "what", "which", "any", "there", "and", "of", "on", "stop", "want", "show",
            "accept", "reject", "request", "requests", "best", "time", "sure", "noon", "morning", "it", "do");
    private static final Set<String> ES = Set.of("el", "la", "los", "las", "de", "del", "que", "con", "para", "por",
            "un", "una", "y", "si", "mi", "viaje", "viajes", "asiento", "asientos", "manana", "hoy", "publica",
            "publicar", "confirmo", "confirmar", "cancela", "cancelar", "parada", "quiero", "cual", "hay", "precio",
            "soles", "solicitud", "acepta", "rechaza", "hora", "dale", "mediodia", "es", "lo");

    private final Map<String, Boolean> englishByUser = new ConcurrentHashMap<>();
    private final ChatClient translator;

    public ReplyLanguage(ChatClient.Builder builder) {
        this.translator = builder.defaultSystem("""
                Translate the text into English. Keep place names, dates, times, prices and numbers.
                Reply only with the translation.
                """).build();
    }

    // Cuenta palabras típicas de cada idioma; si empata, mantiene el idioma anterior (español al inicio)
    public void detect(String username, String message) {
        int en = 0, es = 0;
        String plain = Normalizer.normalize(message == null ? "" : message, Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "").toLowerCase();
        for (String w : plain.split("\\P{L}+")) {
            if (EN.contains(w)) en++;
            if (ES.contains(w)) es++;
        }
        if (en != es) {
            englishByUser.put(username, en > es);
        }
    }

    public boolean isEnglish(String username) {
        return englishByUser.getOrDefault(username, false);
    }

    // Nombre del idioma para el prompt del sistema
    public String name(String username) {
        return isEnglish(username) ? "English" : "español";
    }

    // Textos fijos del servidor
    public String text(String username, String es, String en) {
        return isEnglish(username) ? en : es;
    }

    // Traduce textos que vienen de las tools (resúmenes en español) solo si se habla en inglés
    public String translate(String username, String text) {
        if (!isEnglish(username) || text == null || text.isBlank()) return text;
        try {
            String out = translator.prompt().user(text).call().content();
            return (out == null || out.isBlank()) ? text : out.trim();
        } catch (RuntimeException ex) {
            log.warn("No se pudo traducir: {}", ex.getMessage());
            return text;
        }
    }

    public void clear(String username) {
        englishByUser.remove(username);
    }
}