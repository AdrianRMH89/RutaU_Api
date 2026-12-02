package com.rutau.agent.tools;

import com.rutau.agent.dto.ActionResult;
import com.rutau.agent.dto.PendingRequest;
import com.rutau.dto.request.TripRequestDTO;
import com.rutau.dto.response.SeatRequestResponseDTO;
import com.rutau.dto.response.TripResponseDTO;
import com.rutau.exception.BusinessRuleException;
import com.rutau.exception.ConflictException;
import com.rutau.exception.ResourceNotFoundException;
import com.rutau.model.RequestStatus;
import com.rutau.model.TripStatus;
import com.rutau.service.SeatRequestService;
import com.rutau.service.TripService;
import com.rutau.util.Messages;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

import com.rutau.model.Vehicle;
import com.rutau.repository.VehicleRepository;
import com.rutau.security.CurrentUser;
import com.rutau.agent.AgentActionTracker;

import com.rutau.agent.PendingActionStore;
import com.rutau.agent.dto.PendingAction;
import com.rutau.dto.request.TripStopRequestDTO;
import com.rutau.util.LimaZones;
import com.rutau.dto.request.SeatRequestCreateDTO;
import com.rutau.dto.response.TripStopResponseDTO;

// US24 - El conductor publica un viaje o responde una solicitud con un comando en lenguaje natural.
// Las tools reutilizan TripService y SeatRequestService: las reglas de negocio (vehículo, capacidad,
// bloqueo de asientos, notificaciones) siguen en los servicios.
@Component
@RequiredArgsConstructor
public class DriverAgentTools {

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final String PUBLISH = "PUBLISH_TRIP";
    private static final String SEAT = "REQUEST_SEAT";

    private final TripService tripService;
    private final SeatRequestService seatRequestService;
    private final Messages messages;
    private final VehicleRepository vehicleRepository;
    private final CurrentUser currentUser;
    private final AgentActionTracker tracker;
    private final PendingActionStore pendingStore;


    // ==================== Publicar un viaje ====================

    // US11 - Parada intermedia que dicta el usuario (lugar + distrito)
    public record StopInput(
            @ToolParam(description = "Lugar de la parada, ej. UPC Monterrico") String place,
            @ToolParam(description = "Distrito de Lima de la parada, ej. Santiago de Surco") String district) {}

    @Tool(description = """
            Inicia la publicación de un viaje como conductor.
            NO lo publica: devuelve CONFIRMATION_REQUIRED con el resumen para que el usuario confirme,
            o MISSING_DATA con los datos que faltan. Llámala aunque falten datos y cada vez que el usuario cambie un dato.
            """)
    public ActionResult requestPublishTrip(
            @ToolParam(description = "Lugar de salida", required = false) String origin,
            @ToolParam(description = "Destino", required = false) String destination,
            @ToolParam(description = "Distrito de Lima de salida, ej. Chorrillos para UPC Villa", required = false) String zone,
            @ToolParam(description = "Fecha de salida AAAA-MM-DD", required = false) LocalDate date,
            @ToolParam(description = "Hora de salida HH:mm", required = false) LocalTime time,
            @ToolParam(description = "Asientos que ofrece", required = false) Integer seats,
            @ToolParam(description = "Precio por asiento en soles", required = false) BigDecimal pricePerSeat,
            @ToolParam(description = "Paradas intermedias en el orden de la ruta (máximo 5); vacío si no hay", required = false) List<StopInput> stops) {
        return tracker.record(publish(origin, destination, zone, date, time, seats, pricePerSeat, stops, false));
    }

    @Tool(description = """
            Publica el viaje cuando el usuario YA confirmó (dijo sí, confirmo, dale).
            Usa exactamente los mismos datos que confirmó, incluidas las paradas. Devuelve DONE si quedó publicado.
            """)
    public ActionResult confirmPublishTrip(
            @ToolParam(description = "Lugar de salida") String origin,
            @ToolParam(description = "Destino") String destination,
            @ToolParam(description = "Distrito de Lima de salida") String zone,
            @ToolParam(description = "Fecha de salida AAAA-MM-DD") LocalDate date,
            @ToolParam(description = "Hora de salida HH:mm") LocalTime time,
            @ToolParam(description = "Asientos que ofrece") Integer seats,
            @ToolParam(description = "Precio por asiento en soles") BigDecimal pricePerSeat,
            @ToolParam(description = "Paradas intermedias confirmadas; vacío si no hay", required = false) List<StopInput> stops) {
        return tracker.record(publish(origin, destination, zone, date, time, seats, pricePerSeat, stops, true));
    }

    private ActionResult publish(String origin, String destination, String zone, LocalDate date, LocalTime time,
                                 Integer seats, BigDecimal price, List<StopInput> stops, boolean confirmed) {
        requireStudent();

        // US06 - Sin vehículo registrado no se puede publicar
        Vehicle vehicle = vehicleRepository.findByOwnerId(currentUser.get().getId()).orElse(null);
        if (vehicle == null) {
            return new ActionResult(PUBLISH, "ERROR",
                    "No tienes un vehículo registrado. Regístralo primero en «Mi vehículo».", null);
        }

        // US24 - Escenario de error: falta información obligatoria
        List<String> missing = new ArrayList<>();
        if (isBlank(origin)) missing.add("origen");
        if (isBlank(destination)) missing.add("destino");
        if (!LimaZones.isKnown(zone)) missing.add("distrito de salida (ej. Chorrillos, Santiago de Surco)");
        if (date == null) missing.add("fecha");
        if (time == null) missing.add("hora");
        if (seats == null) missing.add("asientos");
        if (price == null) missing.add("precio por asiento");
        if (!missing.isEmpty()) {
            return new ActionResult(PUBLISH, "MISSING_DATA", "Falta: " + String.join(", ", missing), null);
        }

        String tripZone = zone.trim();
        LocalDateTime departure = LocalDateTime.of(date, time);
        if (!departure.isAfter(LocalDateTime.now())) {
            return new ActionResult(PUBLISH, "ERROR", "La fecha y hora de salida deben ser futuras", null);
        }
        if (seats < 1 || price.signum() < 0) {
            return new ActionResult(PUBLISH, "ERROR", "Los asientos deben ser al menos 1 y el precio no puede ser negativo", null);
        }
        if (seats > vehicle.getCapacity()) {
            return new ActionResult(PUBLISH, "ERROR",
                    "Tu vehículo tiene capacidad para " + vehicle.getCapacity() + " asiento(s)", null);
        }

        // US11 - Paradas: máximo 5, distrito conocido y dentro de la ruta
        List<TripStopRequestDTO> stopDtos = new ArrayList<>();
        List<String> stopNames = new ArrayList<>();
        if (stops != null) {
            if (stops.size() > 5) {
                return new ActionResult(PUBLISH, "ERROR", "Puedes agregar como máximo 5 paradas", null);
            }
            for (StopInput s : stops) {
                if (s == null || isBlank(s.place())) continue;
                if (!LimaZones.isKnown(s.district())) {
                    return new ActionResult(PUBLISH, "MISSING_DATA",
                            "Falta el distrito de la parada " + s.place().trim(), null);
                }
                if (!LimaZones.isOnRoute(tripZone, s.district())) {
                    return new ActionResult(PUBLISH, "ERROR", "La parada " + s.place().trim() + " ("
                            + s.district().trim() + ") queda fuera de la ruta de un viaje que sale de " + tripZone, null);
                }
                stopDtos.add(new TripStopRequestDTO(s.place().trim(), s.district().trim()));
                stopNames.add(s.place().trim() + " (" + s.district().trim() + ")");
            }
        }

        String summary = "%s → %s (zona %s)%s, %s, %d asiento(s), S/ %s por asiento".formatted(
                origin.trim(), destination.trim(), tripZone,
                stopNames.isEmpty() ? "" : ", con parada en " + String.join(", ", stopNames),
                departure.format(FMT), seats, price);

        TripRequestDTO trip = new TripRequestDTO(origin.trim(), destination.trim(), tripZone,
                departure, seats, price, stopDtos);

        if (!confirmed) {
            // Queda pendiente: el botón Confirmar o un «sí» lo ejecutan con estos mismos datos
            pendingStore.save(currentUsername(), new PendingAction(PUBLISH, trip, null, summary));
            return new ActionResult(PUBLISH, "CONFIRMATION_REQUIRED", summary, null);
        }
        try {
            TripResponseDTO saved = tripService.publish(trip);
            pendingStore.clear(currentUsername());
            return new ActionResult(PUBLISH, "DONE", summary, saved.id());
        } catch (RuntimeException ex) {
            return error(PUBLISH, ex);
        }
    }

    // ==================== Pedir asiento como pasajero (US21) ====================

    @Tool(description = """
            Inicia la solicitud de un asiento como PASAJERO en el viaje de otro conductor. No requiere vehículo.
            NO la envía: devuelve CONFIRMATION_REQUIRED con el resumen, AMBIGUOUS si varios viajes coinciden,
            NOT_FOUND si ninguno coincide o MISSING_DATA si falta indicar el viaje.
            Usa el id del viaje que salió en los resultados de la búsqueda; si no lo tienes, usa origen, destino y fecha.
            """)
    public ActionResult requestSeatRequest(
            @ToolParam(description = "Id del viaje (campo id de los resultados de searchTrips)", required = false) Long tripId,
            @ToolParam(description = "Parte del lugar de salida del viaje, ej. 'Plaza Dos de Mayo'", required = false) String origin,
            @ToolParam(description = "Parte del destino del viaje, ej. 'UPC San Miguel'", required = false) String destination,
            @ToolParam(description = "Fecha del viaje AAAA-MM-DD, solo si el usuario la indica", required = false) LocalDate date,
            @ToolParam(description = "Parada donde quiere subir; vacío si sube en el origen", required = false) String pickup) {
        return tracker.record(seat(tripId, origin, destination, date, pickup, false));
    }

    @Tool(description = """
            Envía la solicitud de asiento cuando el usuario YA confirmó (dijo sí, confirmo, dale).
            Usa exactamente el mismo viaje y parada que confirmó. Devuelve DONE si quedó enviada.
            """)
    public ActionResult confirmSeatRequest(
            @ToolParam(description = "Id del viaje", required = false) Long tripId,
            @ToolParam(description = "Parte del lugar de salida", required = false) String origin,
            @ToolParam(description = "Parte del destino", required = false) String destination,
            @ToolParam(description = "Fecha del viaje AAAA-MM-DD", required = false) LocalDate date,
            @ToolParam(description = "Parada donde sube; vacío si sube en el origen", required = false) String pickup) {
        return tracker.record(seat(tripId, origin, destination, date, pickup, true));
    }

    private ActionResult seat(Long tripId, String origin, String destination, LocalDate date,
                              String pickup, boolean confirmed) {
        requireStudent();
        Long me = currentUser.get().getId();

        // 1) Encontrar el viaje: por id (de la búsqueda) o por origen/destino/fecha
        TripResponseDTO trip;
        try {
            if (tripId != null) {
                trip = tripService.getById(tripId);
            } else {
                if (isBlank(origin) && isBlank(destination)) {
                    return new ActionResult(SEAT, "MISSING_DATA", "Falta indicar el viaje: origen, destino o fecha", null);
                }
                List<TripResponseDTO> matches = tripService.getActiveTrips().stream()
                        .filter(t -> !t.driverId().equals(me))
                        .filter(t -> isBlank(origin) || normalize(t.origin()).contains(normalize(origin)))
                        .filter(t -> isBlank(destination) || normalize(t.destination()).contains(normalize(destination)))
                        .filter(t -> date == null || t.departureTime().toLocalDate().equals(date))
                        .toList();
                if (matches.isEmpty()) {
                    return new ActionResult(SEAT, "NOT_FOUND", "No encontré un viaje disponible con esos datos", null);
                }
                if (matches.size() > 1) {
                    String options = String.join("; ", matches.stream().limit(5).map(this::describe).toList());
                    return new ActionResult(SEAT, "AMBIGUOUS",
                            "Hay " + matches.size() + " viajes que coinciden: " + options, null);
                }
                trip = matches.get(0);
            }
        } catch (RuntimeException ex) {
            return error(SEAT, ex);   // ej. el viaje no existe
        }

        // 2) Validaciones rápidas para avisar antes de confirmar (el servicio las repite al enviar)
        if (trip.driverId().equals(me)) {
            return new ActionResult(SEAT, "ERROR", "No puedes solicitar un asiento en tu propio viaje", null);
        }
        if (trip.availableSeats() == null || trip.availableSeats() <= 0) {
            return new ActionResult(SEAT, "ERROR", "Ese viaje ya no tiene asientos disponibles", null);
        }

        // 3) Parada (US11): si no la dice, sube en el origen
        Long stopId = null;
        String where = "en el origen (" + trip.origin() + ")";
        if (!isBlank(pickup)) {
            List<TripStopResponseDTO> stops = trip.stops() == null ? List.of() : trip.stops();
            TripStopResponseDTO stop = stops.stream()
                    .filter(s -> normalize(s.address()).contains(normalize(pickup))
                            || normalize(pickup).contains(normalize(s.address())))
                    .findFirst().orElse(null);
            if (stop == null) {
                String list = stops.isEmpty() ? "este viaje no tiene paradas"
                        : "paradas del viaje: " + String.join(", ", stops.stream().map(TripStopResponseDTO::address).toList());
                return new ActionResult(SEAT, "MISSING_DATA", "No encontré esa parada; " + list, null);
            }
            stopId = stop.id();
            where = "en la parada " + stop.address();
        }

        String summary = "Asiento en %s, subes %s, S/ %s".formatted(describe(trip), where, trip.pricePerSeat());
        SeatRequestCreateDTO dto = new SeatRequestCreateDTO(trip.id(), false, stopId);

        if (!confirmed) {
            pendingStore.save(currentUsername(), new PendingAction(SEAT, null, null, dto, summary));
            return new ActionResult(SEAT, "CONFIRMATION_REQUIRED", summary, null);
        }
        try {
            SeatRequestResponseDTO saved = seatRequestService.request(dto);   // US03/US20: notifica al conductor
            pendingStore.clear(currentUsername());
            return new ActionResult(SEAT, "DONE", summary, saved.id());
        } catch (RuntimeException ex) {
            return error(SEAT, ex);   // ej. ya lo solicitaste, viaje lleno o cruce de horarios
        }
    }

    private String describe(TripResponseDTO t) {
        return "%s → %s del %s con %s".formatted(t.origin(), t.destination(),
                t.departureTime().format(FMT), t.driverName());
    }

    // ==================== Responder solicitudes ====================

    @Tool(description = """
            Lista las solicitudes pendientes de los viajes activos del conductor autenticado.
            Úsala para mostrar opciones cuando haya varias coincidencias o el usuario pregunte qué solicitudes tiene.
            """)
    public List<PendingRequest> myPendingRequests() {
        requireStudent();
        tracker.queried("myPendingRequests");
        return findPending(null, null);
    }

    @Tool(description = """
            Inicia la respuesta (aceptar o rechazar) a la solicitud de un pasajero en uno de mis viajes.
            NO la ejecuta: devuelve CONFIRMATION_REQUIRED con el resumen, AMBIGUOUS si varias coinciden,
            NOT_FOUND si ninguna coincide o MISSING_DATA si falta el pasajero.
            """)
    public ActionResult requestRespondToRequest(
            @ToolParam(description = "Nombre o parte del nombre del pasajero", required = false) String passengerName,
            @ToolParam(description = "ACCEPT para aceptar o REJECT para rechazar") String decision,
            @ToolParam(description = "Fecha del viaje AAAA-MM-DD, solo si el usuario la indica", required = false) LocalDate tripDate) {
        return tracker.record(respond(passengerName, decision, tripDate, false));
    }

    @Tool(description = """
            Acepta o rechaza la solicitud cuando el usuario YA confirmó (dijo sí, confirmo, dale).
            Es la única forma de responder una solicitud. Usa los mismos datos que confirmó. Devuelve DONE si se ejecutó.
            """)
    public ActionResult confirmRespondToRequest(
            @ToolParam(description = "Nombre o parte del nombre del pasajero") String passengerName,
            @ToolParam(description = "ACCEPT para aceptar o REJECT para rechazar") String decision,
            @ToolParam(description = "Fecha del viaje AAAA-MM-DD, solo si se indicó", required = false) LocalDate tripDate) {
        return tracker.record(respond(passengerName, decision, tripDate, true));
    }

    private ActionResult respond(String passengerName, String decision, LocalDate tripDate, boolean confirmed) {
        requireStudent();
        boolean accept = !"REJECT".equalsIgnoreCase(decision == null ? "" : decision.trim());
        String type = accept ? "ACCEPT_REQUEST" : "REJECT_REQUEST";

        if (isBlank(passengerName)) {
            return new ActionResult(type, "MISSING_DATA", "Falta el nombre del pasajero", null);
        }
        List<PendingRequest> matches = findPending(passengerName, tripDate);
        if (matches.isEmpty()) {
            return new ActionResult(type, "NOT_FOUND", "No hay solicitudes pendientes de " + passengerName, null);
        }
        if (matches.size() > 1) {
            return new ActionResult(type, "AMBIGUOUS", "Hay " + matches.size() + " solicitudes que coinciden", null);
        }

        PendingRequest r = matches.get(0);
        String summary = "%s la solicitud de %s para el viaje %s del %s".formatted(
                accept ? "Aceptar" : "Rechazar", r.passengerName(), r.route(), r.departure());

        if (!confirmed) {
            pendingStore.save(currentUsername(), new PendingAction(type, null, r.requestId(), summary));
            return new ActionResult(type, "CONFIRMATION_REQUIRED", summary, null);
        }
        try {
            if (accept) {
                seatRequestService.accept(r.requestId());   // US04/US05: descuenta el asiento con bloqueo
            } else {
                seatRequestService.reject(r.requestId());
            }
            return new ActionResult(type, "DONE", summary, r.requestId());
        } catch (RuntimeException ex) {
            return error(type, ex);   // ej. el viaje ya está completo
        }
    }

    // El conductor no conoce ids: el servidor busca la solicitud por el nombre del pasajero (y la fecha, si la dijo)
    private List<PendingRequest> findPending(String passengerName, LocalDate tripDate) {
        String wanted = isBlank(passengerName) ? null : normalize(passengerName);
        return tripService.getMyTrips().stream()
                .filter(t -> t.status() == TripStatus.SCHEDULED || t.status() == TripStatus.FULL)
                .filter(t -> tripDate == null || t.departureTime().toLocalDate().equals(tripDate))
                .flatMap(t -> seatRequestService.getRequestsForMyTrip(t.id()).stream())
                .filter(r -> r.status() == RequestStatus.PENDING)
                .filter(r -> wanted == null || normalize(r.passengerName()).contains(wanted))
                .map(this::toPending)
                .toList();
    }

    private PendingRequest toPending(SeatRequestResponseDTO r) {
        return new PendingRequest(r.id(), r.passengerName(), r.origin() + " → " + r.destination(),
                r.departureTime().format(FMT), r.pickupPoint() != null ? r.pickupPoint() : "origen");
    }

    // US24 - Ejecuta la acción que el usuario confirmó con el botón (no depende del modelo)
    public ActionResult execute(PendingAction p) {
        requireStudent();
        try {
            // Acciones de cuenta (cancelar, marcar realizado, calificar, vehículo, reportar)
            if (p.run() != null) {
                return p.run().get();
            }
            if (SEAT.equals(p.type())) {
                SeatRequestResponseDTO saved = seatRequestService.request(p.seat());
                return new ActionResult(SEAT, "DONE", p.summary(), saved.id());
            }

            if (PUBLISH.equals(p.type())) {
                TripResponseDTO trip = tripService.publish(p.trip());
                return new ActionResult(PUBLISH, "DONE", p.summary(), trip.id());
            }
            if ("ACCEPT_REQUEST".equals(p.type())) {
                seatRequestService.accept(p.requestId());
            } else {
                seatRequestService.reject(p.requestId());
            }
            return new ActionResult(p.type(), "DONE", p.summary(), p.requestId());
        } catch (RuntimeException ex) {
            return error(p.type(), ex);
        }
    }

    private String currentUsername() {
        return SecurityContextHolder.getContext().getAuthentication().getName();
    }

    // Solo un estudiante (rol USER) publica viajes o responde solicitudes; el administrador no.
    private void requireStudent() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        boolean isStudent = auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> a.getAuthority().equals("ROLE_USER"));
        if (!isStudent) {
            throw new AccessDeniedException("Solo un estudiante puede publicar viajes o responder solicitudes");
        }
    }

    // Las excepciones de los servicios traen una clave de i18n: se traduce para que el modelo la explique
    private ActionResult error(String type, RuntimeException ex) {
        Object[] args = ex instanceof BusinessRuleException b ? b.getArgs()
                : ex instanceof ConflictException c ? c.getArgs()
                : ex instanceof ResourceNotFoundException n ? n.getArgs()
                : new Object[0];
        return new ActionResult(type, "ERROR", messages.get(ex.getMessage(), args), null);
    }

    private static String normalize(String s) {
        return Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase().trim();
    }

    private boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}