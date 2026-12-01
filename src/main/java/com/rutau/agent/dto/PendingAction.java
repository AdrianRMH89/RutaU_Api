package com.rutau.agent.dto;

import com.rutau.dto.request.TripRequestDTO;

// US24 - Acción que el agente preparó y que espera el botón Confirmar.
// type: PUBLISH_TRIP, ACCEPT_REQUEST o REJECT_REQUEST. trip solo para publicar; requestId solo para solicitudes.
public record PendingAction(String type, TripRequestDTO trip, Long requestId, String summary) {}