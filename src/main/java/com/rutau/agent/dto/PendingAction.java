package com.rutau.agent.dto;

import com.rutau.dto.request.SeatRequestCreateDTO;
import com.rutau.dto.request.TripRequestDTO;

import java.util.function.Supplier;

// US21/US24 - Acción que el agente preparó y que espera el botón Confirmar (o un «sí»).
// type: PUBLISH_TRIP (trip), ACCEPT_REQUEST / REJECT_REQUEST (requestId), REQUEST_SEAT (seat)
// o una acción de cuenta (CANCEL_SEAT, CANCEL_TRIP, COMPLETE_TRIP, RATE, VEHICLE, REPORT) que trae su propio "run".
public record PendingAction(String type, TripRequestDTO trip, Long requestId,
                            SeatRequestCreateDTO seat, String summary, Supplier<ActionResult> run) {

    // Pedir asiento
    public PendingAction(String type, TripRequestDTO trip, Long requestId, SeatRequestCreateDTO seat, String summary) {
        this(type, trip, requestId, seat, summary, null);
    }

    // Publicar viaje y responder solicitudes
    public PendingAction(String type, TripRequestDTO trip, Long requestId, String summary) {
        this(type, trip, requestId, null, summary, null);
    }

    // Acciones de cuenta: lo que se ejecuta al confirmar va en "run"
    public static PendingAction of(String type, String summary, Supplier<ActionResult> run) {
        return new PendingAction(type, null, null, null, summary, run);
    }
}
