package com.rutau.agent.dto;

import com.rutau.dto.request.SeatRequestCreateDTO;
import com.rutau.dto.request.TripRequestDTO;

// US24/US21 - Acción que el agente preparó y que espera el botón Confirmar.
// type: PUBLISH_TRIP (trip), ACCEPT_REQUEST / REJECT_REQUEST (requestId) o REQUEST_SEAT (seat).
public record PendingAction(String type, TripRequestDTO trip, Long requestId,
                            SeatRequestCreateDTO seat, String summary) {

    // Constructor corto: publicar viaje y responder solicitudes no llevan asiento
    public PendingAction(String type, TripRequestDTO trip, Long requestId, String summary) {
        this(type, trip, requestId, null, summary);
    }
}