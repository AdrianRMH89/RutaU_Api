package com.rutau.agent.tools;

import com.rutau.agent.AgentActionTracker;
import com.rutau.agent.PendingActionStore;
import com.rutau.agent.dto.ActionResult;
import com.rutau.agent.dto.PendingAction;
import com.rutau.dto.request.CancelRequestDTO;
import com.rutau.dto.request.CompleteTripRequestDTO;
import com.rutau.dto.request.RatingRequestDTO;
import com.rutau.dto.request.ReportCreateDTO;
import com.rutau.dto.request.VehicleRequestDTO;
import com.rutau.dto.response.PublicProfileResponseDTO;
import com.rutau.dto.response.RatingHistoryResponseDTO;
import com.rutau.dto.response.RatingResponseDTO;
import com.rutau.dto.response.ReportResponseDTO;
import com.rutau.dto.response.SeatRequestResponseDTO;
import com.rutau.dto.response.TripHistoryItemDTO;
import com.rutau.dto.response.TripHistoryResponseDTO;
import com.rutau.dto.response.TripResponseDTO;
import com.rutau.dto.response.VehicleResponseDTO;
import com.rutau.model.ReportStatus;
import com.rutau.model.RequestStatus;
import com.rutau.model.TripStatus;
import com.rutau.model.User;
import com.rutau.model.Vehicle;
import com.rutau.repository.UserRepository;
import com.rutau.repository.VehicleRepository;
import com.rutau.security.CurrentUser;
import com.rutau.service.HistoryService;
import com.rutau.service.ModerationService;
import com.rutau.service.NotificationService;
import com.rutau.service.RatingService;
import com.rutau.service.SeatRequestService;
import com.rutau.service.TripService;
import com.rutau.service.UserService;
import com.rutau.service.VehicleService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.text.Normalizer;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

// Grupo 1 y 2 del asistente: "conoce tu cuenta" (solo lectura) y acciones de cuenta con confirmación.
// Todas las tools reutilizan los servicios de la API, así se aplican las mismas reglas que en la web.
@Slf4j
@Component
@RequiredArgsConstructor
public class AccountAgentTools {

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final Pattern PLATE = Pattern.compile("^[A-Z0-9]{3}-[0-9]{3}$");

    public static final String CANCEL_SEAT = "CANCEL_SEAT";
    public static final String CANCEL_TRIP = "CANCEL_TRIP";
    public static final String COMPLETE_TRIP = "COMPLETE_TRIP";
    public static final String RATE = "RATE";
    public static final String VEHICLE = "VEHICLE";
    public static final String REPORT = "REPORT";

    private final TripService tripService;
    private final SeatRequestService seatRequestService;
    private final NotificationService notificationService;
    private final RatingService ratingService;
    private final HistoryService historyService;
    private final UserService userService;
    private final VehicleService vehicleService;
    private final ModerationService moderationService;
    private final VehicleRepository vehicleRepository;
    private final UserRepository userRepository;
    private final CurrentUser currentUser;
    private final AgentActionTracker tracker;
    private final PendingActionStore pendingStore;

    // ==================== Lo que el modelo "ve" ====================

    public record MyTrip(Long tripId, String route, String departure, String status, int freeSeats,
                         int totalSeats, List<String> acceptedPassengers, List<String> pendingPassengers) {}

    public record MyRequest(Long requestId, Long tripId, String route, String departure,
                            String status, String pickup) {}

    public record MyNotifications(long unread, List<String> latest) {}

    public record Reputation(String name, String average, long totalRatings, Long completedTrips,
                             List<String> lastComments) {}

    public record PastTrip(Long tripId, String myRole, String route, String date, String status,
                           String otherParty) {}

    // Saludo de la pantalla del asistente (no es una tool)
    public record WelcomeResponse(String message, List<String> suggestions) {}

    private record Rateable(Long tripId, Long userId, String name, String route, LocalDateTime when) {}

    // ==================== GRUPO 1 · Conocer la cuenta (solo lectura) ====================

    @Tool(description = """
            Lista los viajes que el usuario publicó como CONDUCTOR y que aún no terminan (programados o llenos),
            con asientos libres, pasajeros aceptados y solicitudes pendientes.
            Úsala para "mis viajes", "¿qué tengo mañana?", "¿quién va conmigo?", "¿tengo solicitudes?".
            """)
    public List<MyTrip> myUpcomingTrips() {
        tracker.queried("myUpcomingTrips");
        return activeTripsAsDriver().stream().limit(8).map(this::toMyTrip).toList();
    }

    @Tool(description = """
            Lista las solicitudes de asiento que el usuario hizo como PASAJERO y su estado
            (pendiente, aceptada, rechazada, cancelada, realizada).
            Úsala para "¿me aceptaron?", "mis solicitudes", "¿en qué viaje voy mañana?".
            """)
    public List<MyRequest> myRequests(
            @ToolParam(description = "true para incluir también las pasadas, rechazadas o canceladas", required = false)
            Boolean includeHistory) {
        tracker.queried("myRequests");
        boolean all = Boolean.TRUE.equals(includeHistory);
        return seatRequestService.getMyRequests().stream()
                .filter(r -> all || isActive(r))
                .sorted(Comparator.comparing(SeatRequestResponseDTO::departureTime))
                .limit(10)
                .map(r -> new MyRequest(r.id(), r.tripId(), r.origin() + " → " + r.destination(),
                        r.departureTime().format(FMT), label(r.status()),
                        r.pickupPoint() != null ? r.pickupPoint() : "origen del viaje"))
                .toList();
    }

    @Tool(description = """
            Muestra las notificaciones más recientes del usuario y cuántas no ha leído.
            Úsala para "¿tengo novedades?", "¿qué notificaciones tengo?".
            """)
    public MyNotifications myNotifications() {
        tracker.queried("myNotifications");
        List<String> latest = notificationService.getMyNotifications().stream()
                .limit(8)
                .map(n -> n.createdAt().format(FMT) + " · " + n.message()
                        + (Boolean.TRUE.equals(n.read()) ? "" : " (sin leer)"))
                .toList();
        return new MyNotifications(notificationService.countUnread(), latest);
    }

    @Tool(description = """
            Reputación de una persona: promedio de estrellas, cantidad de calificaciones y viajes realizados.
            Sin nombre devuelve la reputación del propio usuario con sus últimos comentarios.
            Úsala para "¿cuál es mi reputación?", "¿qué tal es Lucía como conductora?".
            """)
    public Reputation reputation(
            @ToolParam(description = "Nombre de la persona; vacío para el propio usuario", required = false)
            String personName) {
        tracker.queried("reputation");
        if (isBlank(personName)) {
            RatingHistoryResponseDTO mine = ratingService.getMyRatings(null);
            List<String> comments = mine.ratings().stream()
                    .filter(r -> !isBlank(r.comment()))
                    .limit(3)
                    .map(r -> r.score() + "★ de " + r.raterName() + ": " + r.comment())
                    .toList();
            String average = mine.average() == null ? "sin calificaciones todavía"
                    : String.format(Locale.ROOT, "%.1f / 5", mine.average());
            return new Reputation(currentUser.get().getFullName(), average,
                    mine.total() == null ? 0 : mine.total(), null, comments);
        }
        Map.Entry<Long, String> person = findPerson(personName);
        if (person == null) {
            return new Reputation(personName, "no encontré a esa persona en tus viajes ni en los viajes disponibles",
                    0, null, List.of());
        }
        PublicProfileResponseDTO p = userService.getPublicProfile(person.getKey());
        return new Reputation(p.fullName(), p.ratingLabel(),
                p.totalRatings() == null ? 0 : p.totalRatings(), p.completedTrips(), List.of());
    }

    @Tool(description = """
            Historial de viajes ya terminados del usuario, como conductor y como pasajero (los más recientes primero).
            Úsala para "mi historial", "¿con quién viajé?" o antes de calificar.
            """)
    public List<PastTrip> myPastTrips() {
        tracker.queried("myPastTrips");
        TripHistoryResponseDTO h = historyService.getMyHistory();
        return Stream.concat(h.asDriver().stream(), h.asPassenger().stream())
                .sorted(Comparator.comparing(TripHistoryItemDTO::departureTime).reversed())
                .limit(10)
                .map(i -> new PastTrip(i.tripId(), "DRIVER".equals(i.role()) ? "conductor" : "pasajero",
                        i.origin() + " → " + i.destination(), i.departureTime().format(FMT),
                        label(i.status()), i.otherParty()))
                .toList();
    }

    // ==================== GRUPO 2 · Acciones con confirmación ====================
    // Ninguna ejecuta nada: dejan la acción pendiente y el usuario la confirma con el botón o con un «sí».

    @Tool(description = """
            Prepara la cancelación de una solicitud de asiento del usuario como PASAJERO (pendiente o aceptada).
            NO la cancela: devuelve CONFIRMATION_REQUIRED, MISSING_DATA (falta el motivo), AMBIGUOUS o NOT_FOUND.
            """)
    public ActionResult prepareCancelSeatRequest(
            @ToolParam(description = "Parte del origen o destino del viaje, ej. 'UPC Villa'", required = false) String trip,
            @ToolParam(description = "Fecha del viaje AAAA-MM-DD", required = false) LocalDate date,
            @ToolParam(description = "Motivo de la cancelación, en palabras del usuario", required = false) String reason) {
        tracker.queried("prepareCancelSeatRequest");
        requireStudent();
        List<SeatRequestResponseDTO> mine = seatRequestService.getMyRequests().stream()
                .filter(this::isActive)
                .filter(r -> date == null || r.departureTime().toLocalDate().equals(date))
                .sorted(Comparator.comparing(SeatRequestResponseDTO::departureTime))
                .toList();
        // Busca por origen, destino o nombre del conductor; si nada coincide, muestra todas para elegir
        List<SeatRequestResponseDTO> found = narrow(mine, trip, r -> r.origin() + " " + r.destination() + " "
                + tripService.getById(r.tripId()).driverName());
        if (found.isEmpty()) {
            return fail(CANCEL_SEAT, "NOT_FOUND", "No tienes solicitudes activas que coincidan");
        }
        if (found.size() > 1) {
            return fail(CANCEL_SEAT, "AMBIGUOUS", "Tienes varias solicitudes activas: "
                    + String.join("; ", found.stream().map(this::describe).toList()));
        }
        if (isBlank(reason)) {
            return fail(CANCEL_SEAT, "MISSING_DATA", "Falta el motivo de la cancelación");
        }
        SeatRequestResponseDTO r = found.get(0);
        String summary = "Cancelar tu solicitud (" + label(r.status()) + ") en " + describe(r) + ". Motivo: " + reason.trim();
        return prepare(CANCEL_SEAT, summary, () -> {
            seatRequestService.cancelByPassenger(r.id(), new CancelRequestDTO(reason.trim()));
            return done(CANCEL_SEAT, summary + ". Se avisó al conductor.", r.id());
        });
    }

    @Tool(description = """
            Prepara la cancelación de un viaje que el usuario publicó como CONDUCTOR. Se avisa a los pasajeros.
            NO lo cancela: devuelve CONFIRMATION_REQUIRED, MISSING_DATA (falta el motivo), AMBIGUOUS o NOT_FOUND.
            """)
    public ActionResult prepareCancelTrip(
            @ToolParam(description = "Parte del origen o destino del viaje", required = false) String trip,
            @ToolParam(description = "Fecha del viaje AAAA-MM-DD", required = false) LocalDate date,
            @ToolParam(description = "Motivo de la cancelación, en palabras del usuario", required = false) String reason) {
        tracker.queried("prepareCancelTrip");
        requireStudent();
        List<TripResponseDTO> found = findMyActiveTrips(trip, date);
        if (found.isEmpty()) {
            return fail(CANCEL_TRIP, "NOT_FOUND", "No tienes viajes programados que coincidan");
        }
        if (found.size() > 1) {
            return fail(CANCEL_TRIP, "AMBIGUOUS", "Tienes varios viajes programados: "
                    + String.join("; ", found.stream().map(this::describe).toList()));
        }
        if (isBlank(reason)) {
            return fail(CANCEL_TRIP, "MISSING_DATA", "Falta el motivo de la cancelación");
        }
        TripResponseDTO t = found.get(0);
        long affected = seatRequestService.getRequestsForMyTrip(t.id()).stream()
                .filter(this::isActive).count();
        String summary = "Cancelar tu viaje " + describe(t) + ". Motivo: " + reason.trim()
                + (affected > 0 ? ". Se avisará a " + affected + " pasajero(s)" : "");
        return prepare(CANCEL_TRIP, summary, () -> {
            tripService.cancel(t.id(), new CancelRequestDTO(reason.trim()));
            return done(CANCEL_TRIP, summary, t.id());
        });
    }

    @Tool(description = """
            Prepara marcar como REALIZADO un viaje que el usuario publicó como conductor. Habilita las calificaciones.
            NO lo marca: devuelve CONFIRMATION_REQUIRED, AMBIGUOUS o NOT_FOUND.
            """)
    public ActionResult prepareCompleteTrip(
            @ToolParam(description = "Parte del origen o destino del viaje", required = false) String trip,
            @ToolParam(description = "Fecha del viaje AAAA-MM-DD", required = false) LocalDate date) {
        tracker.queried("prepareCompleteTrip");
        requireStudent();
        List<TripResponseDTO> found = findMyActiveTrips(trip, date);
        if (found.isEmpty()) {
            return fail(COMPLETE_TRIP, "NOT_FOUND", "No tienes viajes pendientes de marcar como realizados");
        }
        if (found.size() > 1) {
            return fail(COMPLETE_TRIP, "AMBIGUOUS", "Tienes varios viajes: "
                    + String.join("; ", found.stream().map(this::describe).toList()));
        }
        TripResponseDTO t = found.get(0);
        boolean early = LocalDateTime.now().isBefore(t.departureTime());
        String summary = "Marcar como realizado tu viaje " + describe(t)
                + (early ? " (todavía no es la hora de salida)" : "");
        return prepare(COMPLETE_TRIP, summary, () -> {
            tripService.complete(t.id(), new CompleteTripRequestDTO(true, null));
            return done(COMPLETE_TRIP, "Viaje " + describe(t) + " marcado como realizado. Ya pueden calificarse.", t.id());
        });
    }

    @Tool(description = """
            Prepara calificar (1 a 5 estrellas) a alguien con quien el usuario ya hizo un viaje:
            el pasajero califica al conductor y el conductor a sus pasajeros.
            NO califica: devuelve CONFIRMATION_REQUIRED, MISSING_DATA (falta la nota), AMBIGUOUS, NOT_FOUND o ERROR.
            """)
    public ActionResult prepareRating(
            @ToolParam(description = "Nombre de la persona a calificar", required = false) String personName,
            @ToolParam(description = "Parte del origen o destino del viaje", required = false) String trip,
            @ToolParam(description = "Fecha del viaje AAAA-MM-DD", required = false) LocalDate date,
            @ToolParam(description = "Estrellas de 1 a 5", required = false) Integer score,
            @ToolParam(description = "Comentario opcional", required = false) String comment) {
        tracker.queried("prepareRating");
        requireStudent();
        List<Rateable> byPerson = rateables().stream()
                .filter(x -> matches(x.name(), personName))
                .filter(x -> date == null || x.when().toLocalDate().equals(date))
                .sorted(Comparator.comparing(Rateable::when).reversed())
                .toList();
        List<Rateable> found = narrow(byPerson, trip, Rateable::route);
        if (found.isEmpty()) {
            return fail(RATE, "NOT_FOUND", "No encontré un viaje realizado con esa persona para calificar");
        }
        long people = found.stream().map(Rateable::userId).distinct().count();
        if (people > 1) {
            return fail(RATE, "AMBIGUOUS", "Puedes calificar a: " + String.join("; ", found.stream()
                    .map(x -> x.name() + " (" + x.route() + ", " + x.when().format(FMT) + ")").distinct().limit(6).toList()));
        }
        if (score == null) {
            return fail(RATE, "MISSING_DATA", "Falta la calificación de 1 a 5 estrellas");
        }
        if (score < 1 || score > 5) {
            return fail(RATE, "ERROR", "La calificación debe ser de 1 a 5 estrellas");
        }
        Rateable x = found.get(0);   // si viajó varias veces con esa persona, el viaje más reciente
        String text = isBlank(comment) ? null : comment.trim();
        String summary = "Calificar a " + x.name() + " con " + score + "★ por el viaje " + x.route()
                + " del " + x.when().format(FMT) + (text != null ? ". Comentario: " + text : "");
        return prepare(RATE, summary, () -> {
            RatingResponseDTO saved = ratingService.rate(new RatingRequestDTO(x.tripId(), x.userId(), score, text));
            return done(RATE, summary, saved.id());
        });
    }

    @Tool(description = """
            Prepara registrar o actualizar el vehículo del usuario: marca, modelo, color, placa (formato ABC-123)
            y asientos para pasajeros (1 a 8). Para actualizar basta enviar lo que cambia.
            NO lo guarda: devuelve CONFIRMATION_REQUIRED, MISSING_DATA o ERROR.
            """)
    public ActionResult prepareVehicle(
            @ToolParam(description = "Marca, ej. Toyota", required = false) String brand,
            @ToolParam(description = "Modelo, ej. Yaris", required = false) String model,
            @ToolParam(description = "Color", required = false) String color,
            @ToolParam(description = "Placa, ej. ABC-123", required = false) String plate,
            @ToolParam(description = "Asientos para pasajeros, sin contar al conductor", required = false) Integer seats) {
        tracker.queried("prepareVehicle");
        requireStudent();
        Vehicle current = vehicleRepository.findByOwnerId(currentUser.get().getId()).orElse(null);
        boolean update = current != null;
        String b = firstNonBlank(brand, update ? current.getBrand() : null);
        String m = firstNonBlank(model, update ? current.getModel() : null);
        String c = firstNonBlank(color, update ? current.getColor() : null);
        String p = firstNonBlank(plate, update ? current.getPlate() : null);
        Integer s = seats != null ? seats : update ? current.getCapacity() : null;

        List<String> missing = new ArrayList<>();
        if (b == null) missing.add("marca");
        if (m == null) missing.add("modelo");
        if (p == null) missing.add("placa");
        if (s == null) missing.add("asientos para pasajeros");
        if (!missing.isEmpty()) {
            return fail(VEHICLE, "MISSING_DATA", "Falta: " + String.join(", ", missing));
        }
        String normalizedPlate = p.trim().toUpperCase().replace(" ", "");
        if (!PLATE.matcher(normalizedPlate).matches()) {
            return fail(VEHICLE, "ERROR", "La placa debe tener el formato ABC-123");
        }
        if (s < 1 || s > 8) {
            return fail(VEHICLE, "ERROR", "Los asientos para pasajeros deben ser entre 1 y 8");
        }
        VehicleRequestDTO dto = new VehicleRequestDTO(b, m, c, normalizedPlate, s);
        String summary = (update ? "Actualizar tu vehículo: " : "Registrar tu vehículo: ") + b + " " + m
                + (c != null ? " " + c : "") + ", placa " + normalizedPlate + ", " + s + " asiento(s) para pasajeros";
        return prepare(VEHICLE, summary, () -> {
            VehicleResponseDTO v = update ? vehicleService.updateMyVehicle(dto) : vehicleService.register(dto);
            return done(VEHICLE, summary, v.id());
        });
    }

    @Tool(description = """
            Prepara un reporte al equipo de RutaU sobre un usuario (conducta, seguridad, no se presentó, etc.).
            NO lo envía: devuelve CONFIRMATION_REQUIRED, MISSING_DATA (falta a quién o qué pasó) o NOT_FOUND.
            """)
    public ActionResult prepareReport(
            @ToolParam(description = "Nombre de la persona a reportar", required = false) String personName,
            @ToolParam(description = "Qué ocurrió, en palabras del usuario", required = false) String reason) {
        tracker.queried("prepareReport");
        requireStudent();
        if (isBlank(personName)) {
            return fail(REPORT, "MISSING_DATA", "Falta indicar a quién quieres reportar");
        }
        Map.Entry<Long, String> person = findPerson(personName);
        if (person == null) {
            return fail(REPORT, "NOT_FOUND", "No encontré a esa persona en tus viajes ni en los viajes disponibles");
        }
        if (person.getKey().equals(currentUser.get().getId())) {
            return fail(REPORT, "ERROR", "No puedes reportarte a ti mismo");
        }
        if (isBlank(reason)) {
            return fail(REPORT, "MISSING_DATA", "Falta contar qué ocurrió");
        }
        String summary = "Reportar a " + person.getValue() + ". Motivo: " + reason.trim();
        return prepare(REPORT, summary, () -> {
            ReportResponseDTO r = moderationService.create(new ReportCreateDTO(person.getKey(), null, reason.trim()));
            return done(REPORT, summary + ". El equipo de RutaU lo revisará.", r.id());
        });
    }

    // ==================== Saludo con contexto (GET /api/agent/welcome) ====================

    public WelcomeResponse welcome() {
        User me = currentUser.get();
        boolean en = "en".equals(LocaleContextHolder.getLocale().getLanguage());
        String first = me.getFullName().trim().split("\\s+")[0];

        if ("ADMIN".equals(me.getRole().name())) {
            int pending = moderationService.list(ReportStatus.PENDING).size();
            return en
                    ? new WelcomeResponse("Hi " + first + ". There " + (pending == 1 ? "is 1 report" : "are " + pending + " reports")
                            + " waiting for moderation. I can summarize route and schedule demand.",
                            List.of("Summarize the most requested routes this week", "Which hours have the most demand?",
                                    "How does moderation work?"))
                    : new WelcomeResponse("Hola " + first + ". Hay " + pending + " reporte(s) pendiente(s) de moderar."
                            + " Puedo resumirte la demanda de rutas y horarios.",
                            List.of("Resúmeme las rutas más pedidas de esta semana", "¿Qué horarios tienen más demanda?",
                                    "¿Cómo funciona la moderación?"));
        }

        List<TripResponseDTO> trips = activeTripsAsDriver();
        long pendingToAnswer = trips.stream()
                .mapToLong(t -> seatRequestService.getRequestsForMyTrip(t.id()).stream()
                        .filter(r -> r.status() == RequestStatus.PENDING).count())
                .sum();
        List<SeatRequestResponseDTO> myActive = seatRequestService.getMyRequests().stream()
                .filter(this::isActive).sorted(Comparator.comparing(SeatRequestResponseDTO::departureTime)).toList();
        long accepted = myActive.stream().filter(r -> r.status() == RequestStatus.ACCEPTED).count();
        long unread = notificationService.countUnread();
        boolean hasVehicle = vehicleRepository.findByOwnerId(me.getId()).isPresent();

        List<String> parts = new ArrayList<>();
        List<String> suggestions = new ArrayList<>();
        if (pendingToAnswer > 0) {
            parts.add(en ? pendingToAnswer + " seat request(s) to answer" : pendingToAnswer + " solicitud(es) por responder");
            suggestions.add(en ? "Which requests do I have pending?" : "¿Qué solicitudes tengo pendientes?");
        }
        if (!trips.isEmpty()) {
            TripResponseDTO next = trips.get(0);
            parts.add((en ? "your next trip as driver is " : "tu próximo viaje como conductor es ") + describe(next));
            suggestions.add(en ? "Who is coming on my next trip?" : "¿Quién va en mi próximo viaje?");
        }
        if (accepted > 0) {
            parts.add(en ? accepted + " confirmed seat(s) as passenger" : accepted + " asiento(s) confirmado(s) como pasajero");
            suggestions.add(en ? "Which trips am I going on?" : "¿En qué viajes voy?");
        } else if (!myActive.isEmpty()) {
            suggestions.add(en ? "Did they accept my request?" : "¿Me aceptaron la solicitud?");
        }
        if (unread > 0) {
            parts.add(en ? unread + " unread notification(s)" : unread + " notificación(es) sin leer");
            suggestions.add(en ? "Do I have any news?" : "¿Tengo novedades?");
        }
        suggestions.add(en ? "Find trips to UPC Monterrico tomorrow morning" : "Busca viajes a UPC Monterrico mañana en la mañana");
        suggestions.add(hasVehicle
                ? (en ? "What time should I publish a trip from Surco?" : "¿A qué hora me conviene publicar desde Surco?")
                : (en ? "How do I register my car?" : "¿Cómo registro mi auto?"));
        suggestions.add(en ? "How does RutaU work?" : "¿Cómo funciona RutaU?");

        String message;
        if (parts.isEmpty()) {
            message = en ? "Hi " + first + ". I'm your RutaU assistant. What can I help you with today?"
                    : "Hola " + first + ". Soy tu asistente de RutaU. ¿En qué te ayudo hoy?";
        } else {
            message = (en ? "Hi " + first + ". You have " : "Hola " + first + ". Tienes ")
                    + String.join(en ? "; " : "; ", parts) + (en ? ". What do you want to do?" : ". ¿Qué quieres hacer?");
        }
        return new WelcomeResponse(message, suggestions.stream().distinct().limit(4).toList());
    }

    // ==================== Ayudantes ====================

    // Viajes del conductor que aún no terminan (también los de horas pasadas que falta marcar como realizados)
    private List<TripResponseDTO> activeTripsAsDriver() {
        return tripService.getMyTrips().stream()
                .filter(t -> t.status() == TripStatus.SCHEDULED || t.status() == TripStatus.FULL)
                .sorted(Comparator.comparing(TripResponseDTO::departureTime))
                .toList();
    }

    private List<TripResponseDTO> findMyActiveTrips(String trip, LocalDate date) {
        List<TripResponseDTO> byDate = activeTripsAsDriver().stream()
                .filter(t -> date == null || t.departureTime().toLocalDate().equals(date))
                .toList();
        return narrow(byDate, trip, t -> t.origin() + " " + t.destination());
    }

    // Filtra por el texto que dio el usuario; si nada coincide (el modelo a veces manda "mañana a las 7"),
    // devuelve la lista completa para que el usuario elija o, si es una sola, se use esa.
    private <T> List<T> narrow(List<T> items, String query, java.util.function.Function<T, String> text) {
        if (isBlank(query)) return items;
        List<T> filtered = items.stream().filter(i -> matches(text.apply(i), query)).toList();
        return filtered.isEmpty() ? items : filtered;
    }

    private MyTrip toMyTrip(TripResponseDTO t) {
        List<SeatRequestResponseDTO> requests = seatRequestService.getRequestsForMyTrip(t.id());
        List<String> accepted = requests.stream().filter(r -> r.status() == RequestStatus.ACCEPTED)
                .map(r -> r.passengerName() + pickup(r)).toList();
        List<String> pending = requests.stream().filter(r -> r.status() == RequestStatus.PENDING)
                .map(r -> r.passengerName() + pickup(r)).toList();
        return new MyTrip(t.id(), t.origin() + " → " + t.destination(), t.departureTime().format(FMT),
                label(t.status().name()), t.availableSeats(), t.totalSeats(), accepted, pending);
    }

    // Personas que el usuario puede nombrar: conductores de viajes disponibles, sus pasajeros y sus conductores
    private Map.Entry<Long, String> findPerson(String name) {
        try {
            return lookupPerson(name);
        } catch (RuntimeException ex) {
            log.warn("No se pudo buscar a la persona '{}': {}", name, ex.getMessage());
            return null;
        }
    }

    private Map.Entry<Long, String> lookupPerson(String name) {
        Map<Long, String> people = new LinkedHashMap<>();
        tripService.getActiveTrips().forEach(t -> people.putIfAbsent(t.driverId(), t.driverName()));
        tripService.getMyTrips().stream()
                .sorted(Comparator.comparing(TripResponseDTO::departureTime).reversed())
                .limit(15)
                .forEach(t -> seatRequestService.getRequestsForMyTrip(t.id())
                        .forEach(r -> people.putIfAbsent(r.passengerId(), r.passengerName())));
        seatRequestService.getMyRequests().stream()
                .sorted(Comparator.comparing(SeatRequestResponseDTO::departureTime).reversed())
                .limit(15)
                .forEach(r -> {
                    TripResponseDTO t = tripService.getById(r.tripId());
                    people.putIfAbsent(t.driverId(), t.driverName());
                });
        Map.Entry<Long, String> known = people.entrySet().stream()
                .filter(e -> matches(e.getValue(), name))
                .findFirst()
                .orElse(null);
        if (known != null) return known;
        // Si no está en sus viajes, se busca entre todos los estudiantes por parte del nombre
        return userRepository.findByFullNameContainingIgnoreCase(name.trim()).stream()
                .filter(u -> !"ADMIN".equals(u.getRole().name()))
                .findFirst()
                .map(u -> Map.entry(u.getId(), u.getFullName()))
                .orElse(null);
    }

    // A quiénes puede calificar: el conductor de sus viajes como pasajero y los pasajeros de sus viajes como conductor
    private List<Rateable> rateables() {
        TripHistoryResponseDTO h = historyService.getMyHistory();
        List<Rateable> list = new ArrayList<>();
        h.asPassenger().stream().filter(i -> "COMPLETED".equals(i.status())).limit(10).forEach(i -> {
            TripResponseDTO t = tripService.getById(i.tripId());
            list.add(new Rateable(i.tripId(), t.driverId(), t.driverName(),
                    i.origin() + " → " + i.destination(), i.departureTime()));
        });
        h.asDriver().stream().filter(i -> "COMPLETED".equals(i.status())).limit(10).forEach(i ->
                seatRequestService.getRequestsForMyTrip(i.tripId()).stream()
                        .filter(r -> r.status() == RequestStatus.COMPLETED)
                        .forEach(r -> list.add(new Rateable(i.tripId(), r.passengerId(), r.passengerName(),
                                i.origin() + " → " + i.destination(), i.departureTime()))));
        return list;
    }

    private ActionResult prepare(String type, String summary, Supplier<ActionResult> run) {
        pendingStore.save(currentUsername(), PendingAction.of(type, summary, run));
        return tracker.record(new ActionResult(type, "CONFIRMATION_REQUIRED", summary, null));
    }

    private ActionResult fail(String type, String status, String detail) {
        return tracker.record(new ActionResult(type, status, detail, null));
    }

    private ActionResult done(String type, String detail, Long id) {
        return new ActionResult(type, "DONE", detail, id);
    }

    private boolean isActive(SeatRequestResponseDTO r) {
        return (r.status() == RequestStatus.PENDING || r.status() == RequestStatus.ACCEPTED)
                && r.departureTime().isAfter(LocalDateTime.now().minusHours(12));
    }

    private String describe(TripResponseDTO t) {
        return t.origin() + " → " + t.destination() + " del " + t.departureTime().format(FMT);
    }

    private String describe(SeatRequestResponseDTO r) {
        return r.origin() + " → " + r.destination() + " del " + r.departureTime().format(FMT);
    }

    private String pickup(SeatRequestResponseDTO r) {
        return r.pickupPoint() != null ? " (sube en " + r.pickupPoint() + ")" : "";
    }

    private String label(RequestStatus s) {
        return label(s.name());
    }

    private String label(String status) {
        return switch (status) {
            case "PENDING" -> "pendiente";
            case "ACCEPTED" -> "aceptada";
            case "REJECTED" -> "rechazada";
            case "CANCELLED" -> "cancelado";
            case "COMPLETED" -> "realizado";
            case "SCHEDULED" -> "programado";
            case "FULL" -> "lleno";
            default -> status;
        };
    }

    // Coincidencia flexible: sin tildes, sin mayúsculas; vacío = cualquiera
    private boolean matches(String text, String query) {
        if (isBlank(query)) return true;
        String t = normalize(text);
        for (String word : normalize(query).split("\\s+")) {
            if (word.length() > 2 && !t.contains(word)) return false;
        }
        return true;
    }

    private String firstNonBlank(String value, String fallback) {
        if (!isBlank(value)) return value.trim();
        return isBlank(fallback) ? null : fallback.trim();
    }

    private String currentUsername() {
        return SecurityContextHolder.getContext().getAuthentication().getName();
    }

    private void requireStudent() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        boolean isStudent = auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> a.getAuthority().equals("ROLE_USER"));
        if (!isStudent) {
            throw new AccessDeniedException("Solo un estudiante puede hacer esta acción");
        }
    }

    private static String normalize(String s) {
        return s == null ? "" : Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase().trim();
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
