package com.rutau.agent.dto;

// Voz del agente: lo que entendió de tu voz, la respuesta del agente y esa respuesta en audio (mp3 en Base64)
public record VoiceResponse(
        String transcript,
        ChatResponse response,
        String audio) {}