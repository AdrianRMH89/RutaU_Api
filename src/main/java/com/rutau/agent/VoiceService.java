package com.rutau.agent;

import com.rutau.agent.dto.ChatResponse;
import com.rutau.agent.dto.VoiceResponse;
import com.rutau.exception.BusinessRuleException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.audio.transcription.AudioTranscriptionPrompt;
import org.springframework.ai.audio.transcription.TranscriptionModel;
import org.springframework.ai.audio.tts.TextToSpeechModel;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.Base64;

// Voz del agente: voz -> texto -> agente (mismas tools y memoria) -> texto natural -> voz
@Slf4j
@Service
public class VoiceService {

    // Reescribe la respuesta para que suene natural al leerla en voz alta (una versión por idioma)
    private static final String SPEECH_PROMPT_ES = """
            Reescribe el texto en ESPAÑOL para leerlo en voz alta de forma natural y breve.
            - Fechas: "2 de diciembre" (sin el año si es el año actual).
            - Horas: "7 de la mañana", "8 de la noche", "7 y media de la mañana", "mediodía".
            - Precios: "S/ 5" se dice "5 soles".
            - Quita símbolos: "→" se dice "a"; sin paréntesis; "asiento(s)" se dice "asientos".
            - No agregues ni quites información. No uses listas ni emojis.
            Responde solo con el texto reescrito.
            """;

    private static final String SPEECH_PROMPT_EN = """
            Rewrite the text in ENGLISH so it sounds natural when read aloud. Keep it short.
            If any part is in Spanish, translate it into English.
            - Dates: "December 2nd" (no year if it is the current year).
            - Times: "7 a.m.", "8 p.m.", "7:30 in the morning", "noon".
            - Prices: "S/ 5" is said "5 soles".
            - Remove symbols: "→" is said "to"; no parentheses; "seat(s)" is said "seats".
            - Do not add or remove information. No lists or emojis.
            Reply only with the rewritten text.
            """;

    private final TranscriptionModel transcriptionModel;   // voz a texto (gpt-4o-mini-transcribe)
    private final TextToSpeechModel textToSpeechModel;     // texto a voz (gpt-4o-mini-tts)
    private final AgentService agentService;
    private final ReplyLanguage language;
    private final ChatClient speechWriter;                 // modelo sin tools ni memoria, solo para redactar

    public VoiceService(TranscriptionModel transcriptionModel, TextToSpeechModel textToSpeechModel,
                        AgentService agentService, ReplyLanguage language, ChatClient.Builder builder) {
        this.transcriptionModel = transcriptionModel;
        this.textToSpeechModel = textToSpeechModel;
        this.agentService = agentService;
        this.language = language;
        this.speechWriter = builder.build();
    }

    public VoiceResponse talk(String username, MultipartFile audio) throws IOException {
        if (audio == null || audio.isEmpty()) {
            throw new BusinessRuleException("agent.voice.empty");
        }

        // OpenAI reconoce el formato por la extensión del nombre (webm en Chrome, mp4 en Safari)
        String original = audio.getOriginalFilename();
        String filename = (original != null && original.contains(".")) ? original : "voz.webm";
        Resource resource = new ByteArrayResource(audio.getBytes()) {
            @Override
            public String getFilename() {
                return filename;
            }
        };

        // 1) Voz -> texto
        String transcript = transcriptionModel.call(new AudioTranscriptionPrompt(resource))
                .getResult().getOutput();
        if (transcript == null || transcript.isBlank()) {
            throw new BusinessRuleException("agent.voice.empty");
        }

        // 2) Texto -> el mismo agente del chat (aquí también se detecta el idioma)
        ChatResponse response = agentService.chat(username, transcript.trim());

        // 3) Respuesta -> texto natural en el idioma del usuario -> voz
        byte[] speech = textToSpeechModel.call(toSpeech(username, response.message()));

        return new VoiceResponse(transcript.trim(), response, Base64.getEncoder().encodeToString(speech));
    }

    // Si la reescritura falla, se lee el texto original (la voz nunca se queda sin respuesta)
    private String toSpeech(String username, String text) {
        String prompt = language.isEnglish(username) ? SPEECH_PROMPT_EN : SPEECH_PROMPT_ES;
        try {
            String natural = speechWriter.prompt().system(prompt).user(text).call().content();
            return (natural == null || natural.isBlank()) ? text : natural.trim();
        } catch (RuntimeException ex) {
            log.warn("No se pudo reescribir el texto para la voz: {}", ex.getMessage());
            return text;
        }
    }
}