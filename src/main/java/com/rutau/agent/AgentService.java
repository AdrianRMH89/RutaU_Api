package com.rutau.agent;

import com.rutau.agent.dto.ActionResult;
import com.rutau.agent.dto.ChatResponse;
import com.rutau.agent.dto.PendingAction;
import com.rutau.agent.dto.TripSummary;
import com.rutau.agent.tools.DriverAgentTools;
import com.rutau.model.User;
import com.rutau.repository.VehicleRepository;
import com.rutau.security.CurrentUser;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.stereotype.Service;

import java.text.Normalizer;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.TextStyle;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;

@Service
@Slf4j
@RequiredArgsConstructor
public class AgentService {

    private static final ZoneId LIMA = ZoneId.of("America/Lima");
    // US24 - Palabras con las que el usuario confirma o cancela (escribiendo o hablando, en español o inglés)
    private static final Set<String> YES_WORDS = Set.of("si", "confirmo", "confirmar", "confirma", "dale", "ok", "okay",
            "de", "acuerdo", "acepto", "correcto", "hazlo", "claro", "por", "favor", "publicalo", "aceptala",
            "adelante", "listo", "va", "vale", "perfecto", "procede", "cancelalo", "cancelala", "envialo", "guardalo",
            "registralo", "marcalo", "califica", "reportalo", "solicitalo", "pidelo", "todo", "bien",
            "yes", "confirm", "sure", "please", "do", "it", "i", "go", "ahead");
    private static final Set<String> NO_WORDS = Set.of("no", "cancela", "cancelar", "cancelo", "mejor", "olvidalo",
            "gracias", "nada", "cancel", "nope", "thanks");

    private final ChatClient chatClient;
    private final ChatMemory chatMemory;
    private final CurrentUser currentUser;
    private final AgentActionTracker tracker;
    private final VehicleRepository vehicleRepository;
    private final PendingActionStore pendingStore;
    private final DriverAgentTools driverTools;
    private final ReplyLanguage language;

    // username sale del JWT: cada usuario tiene su propia conversación y nadie lee la de otro
    public ChatResponse chat(String username, String message) {
        // Idioma de respuesta según lo que escribió o dijo el usuario
        language.detect(username, message);

        // US24 - Si hay una acción preparada, el servidor decide si el usuario confirmó o canceló (no el modelo)
        if (pendingStore.has(username)) {
            if (onlyWords(message, YES_WORDS)) {
                return confirm(username);
            }
            if (onlyWords(message, NO_WORDS)) {
                return cancel(username);
            }
            pendingStore.clear(username);   // cambió de tema: la acción preparada ya no vale
        }

        User user = currentUser.get();
        LocalDate today = LocalDate.now(LIMA);
        String todayText = today.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.of("es", "PE")) + " " + today;

        // US06 - El agente sabe desde el inicio si el usuario tiene vehículo (y su capacidad)
        String vehicleText = vehicleRepository.findByOwnerId(user.getId())
                .map(v -> "sí, " + v.getBrand() + " " + v.getModel() + " con capacidad de " + v.getCapacity() + " asiento(s)")
                .orElse("NO tiene vehículo registrado");

        // El agente responde con un objeto (salida estructurada), no con texto libre
        ChatResponse response = ask(username, user, todayText, vehicleText, message);

        // Si dice que hizo o preparó una acción sin llamar a ninguna tool, se le pide una vez más que la use
        if (!tracker.usedAnyTool() && claimsAction(response.action())) {
            log.warn("El modelo reportó una acción sin llamar a ninguna tool: se reintenta una vez");
            response = ask(username, user, todayText, vehicleText, message
                    + "\n\n(Para esto debes llamar a la herramienta que corresponde con todos los datos; no respondas sin llamarla.)");
        }

        // Control: action es lo que de verdad hizo la tool, no lo que escribió el modelo
        ActionResult realAction = tracker.getLastAction();
        String text = response.message();
        if (!tracker.usedAnyTool() && claimsAction(response.action())) {
            log.warn("El modelo volvió a reportar una acción sin ejecutar ninguna tool");
            text = language.text(username,
                    "No pude completar la acción. Repite tu pedido con todos los datos, por favor.",
                    "I couldn't complete the action. Please repeat your request with all the details.");
        }
        // Las tarjetas de viaje solo salen de una búsqueda real (no de "mis viajes" ni inventadas)
        List<TripSummary> trips = tracker.getQueried().contains("searchTrips") && response.trips() != null
                ? response.trips() : List.of();
        return new ChatResponse(text, trips, localized(username, realAction));
    }

    private ChatResponse ask(String username, User user, String todayText, String vehicleText, String message) {
        return chatClient.prompt()
                .system(s -> s.param("today", todayText)
                        .param("name", user.getFullName())
                        .param("role", user.getRole().name())
                        .param("vehicle", vehicleText)
                        .param("language", language.name(username)))
                .user(message)
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, username))
                .call()
                .entity(ChatResponse.class);
    }

    // Botón "Nueva conversación": borra la memoria de este usuario
    public void reset(String username) {
        chatMemory.clear(username);
        pendingStore.clear(username);
        language.clear(username);
    }

    // US24 - Botón Confirmar: ejecuta la acción preparada por el agente
    public ChatResponse confirm(String username) {
        PendingAction pending = pendingStore.take(username);
        if (pending == null) {
            return new ChatResponse(language.text(username,
                    "No hay ninguna acción pendiente de confirmar.",
                    "There is no action waiting for confirmation."), List.of(), null);
        }
        ActionResult result = localized(username, driverTools.execute(pending));
        String text = "DONE".equals(result.status())
                ? language.text(username, "Listo. ", "Done. ") + result.detail()
                : language.text(username, "No se pudo completar: ", "It couldn't be completed: ") + result.detail();
        return new ChatResponse(text, List.of(), result);
    }

    // US24 - Botón Cancelar: descarta la acción preparada
    public ChatResponse cancel(String username) {
        pendingStore.clear(username);
        return new ChatResponse(language.text(username,
                "Acción cancelada. No se hizo ningún cambio.",
                "Action cancelled. Nothing was changed."), List.of(), null);
    }

    // true si el mensaje es corto y todas sus palabras están en la lista (ej. "sí, confirmo", "yes, confirm")
    private boolean onlyWords(String message, Set<String> words) {
        String clean = Normalizer.normalize(message, Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "").toLowerCase().replaceAll("[^a-z ]", " ").trim();
        String[] parts = clean.split("\\s+");
        return !clean.isEmpty() && parts.length <= 4 && Arrays.stream(parts).allMatch(words::contains);
    }

    // El modelo dice que hizo o preparó una acción, pero ninguna tool se ejecutó en este turno
    private static boolean claimsAction(ActionResult a) {
        return a != null && ("DONE".equals(a.status()) || "CONFIRMATION_REQUIRED".equals(a.status()));
    }

    // Traduce el detalle de la tarjeta (viene de las tools en español) si la conversación es en inglés
    private ActionResult localized(String username, ActionResult a) {
        if (a == null || !language.isEnglish(username)) return a;
        return new ActionResult(a.type(), a.status(), language.translate(username, a.detail()), a.id());
    }
}