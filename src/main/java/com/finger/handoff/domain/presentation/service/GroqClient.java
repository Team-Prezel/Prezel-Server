package com.finger.handoff.domain.presentation.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.util.Map;

@Slf4j
@Component
class GroqClient {
    private static final String COMPLETIONS_URL = "https://api.groq.com/openai/v1/chat/completions";
    private static final String MODEL = "openai/gpt-oss-120b";

    private final ObjectMapper objectMapper;
    private final String apiKey;
    private final boolean enabled;

    GroqClient(ObjectMapper objectMapper,
               @Value("${GROQ_API_KEY:}") String apiKey,
               @Value("${GROQ_ENABLED:false}") boolean enabled) {
        if (enabled && apiKey.isBlank()) {
            throw new IllegalStateException("GROQ_API_KEY가 필요합니다.");
        }
        this.objectMapper = objectMapper;
        this.apiKey = apiKey;
        this.enabled = enabled;
    }

    boolean isEnabled() {
        return enabled;
    }

    String generate(Map<String, Object> request, RestTemplate restTemplate) {
        JsonNode source = objectMapper.valueToTree(request);
        var body = objectMapper.createObjectNode();
        body.put("model", MODEL);
        body.put("reasoning_effort", "low");
        body.put("max_completion_tokens", 4096);
        body.put("include_reasoning", false);
        var messages = body.putArray("messages");
        JsonNode instructions = source.path("systemInstruction").path("parts").path(0).path("text");
        if (instructions.isTextual()) {
            messages.addObject().put("role", "system").put("content", instructions.asText());
        }
        messages.addObject().put("role", "user")
                .put("content", source.path("contents").path(0).path("parts").path(0).path("text").asText());
        body.putObject("response_format").put("type", "json_schema").putObject("json_schema")
                .put("name", "presentation_analysis")
                .put("strict", true)
                .set("schema", source.path("generationConfig").path("responseJsonSchema"));

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(apiKey);
        try {
            String response = postWithRateLimitRetry(restTemplate, new HttpEntity<>(body, headers));
            if (response == null || response.isBlank()) {
                throw new IllegalStateException("Groq API 응답이 비어 있습니다.");
            }
            JsonNode choice = objectMapper.readTree(response).path("choices").path(0);
            String finishReason = choice.path("finish_reason").asText();
            if (!"stop".equals(finishReason)) {
                log.warn("Groq 응답 생성 중단 - finishReason: {}", safeCode(finishReason));
                throw new IllegalStateException("Groq 응답 생성 중단 (" + safeCode(finishReason) + ")");
            }
            String text = choice.path("message").path("content").asText("");
            if (text.isBlank()) throw new IllegalStateException("Groq 응답에 최종 텍스트가 없습니다.");
            JsonNode result = objectMapper.readTree(text);
            if (!result.isObject()) throw new IllegalStateException("Groq 응답에 JSON 객체가 없습니다.");
            return objectMapper.writeValueAsString(result);
        } catch (HttpStatusCodeException exception) {
            String code = "unspecified";
            try {
                code = safeCode(objectMapper.readTree(exception.getResponseBodyAsString())
                        .path("error").path("code").asText());
            } catch (JsonProcessingException ignored) {
                // The HTTP status is enough to diagnose a non-JSON error.
            }
            throw new IllegalStateException("Groq API 요청 실패 (HTTP " + exception.getStatusCode().value() + ", " + code + ")");
        } catch (RestClientException exception) {
            Throwable cause = exception;
            while (cause.getCause() != null) cause = cause.getCause();
            throw new IllegalStateException("Groq API 통신 실패 (" + cause.getClass().getSimpleName() + ")");
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Groq 응답의 JSON 형식이 잘못되었습니다.");
        }
    }

    private String postWithRateLimitRetry(RestTemplate restTemplate, HttpEntity<?> entity) {
        for (int attempt = 0; ; attempt++) {
            try {
                return restTemplate.postForObject(COMPLETIONS_URL, entity, String.class);
            } catch (HttpStatusCodeException exception) {
                if (exception.getStatusCode().value() != 429 || attempt >= 3) throw exception;
                String header = exception.getResponseHeaders() == null
                        ? null : exception.getResponseHeaders().getFirst("Retry-After");
                if (header == null || !header.matches("\\d{1,2}(\\.\\d+)?")) throw exception;
                double seconds = Double.parseDouble(header);
                if (seconds > 60) throw exception;
                log.info("Groq 요청 한도 대기 - retry: {}, seconds: {}", attempt + 1, seconds);
                try {
                    // Groq can round Retry-After down to a whole second.
                    Thread.sleep((long) Math.ceil(seconds * 1000) + 1000);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Groq 재시도 대기가 중단됐습니다.");
                }
            }
        }
    }

    private static String safeCode(String value) {
        return value.matches("[a-zA-Z0-9_]{1,80}") ? value : "unspecified";
    }
}
