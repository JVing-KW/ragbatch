package com.example.ragbatch;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Colab 의 Ollama 가 응답하는지 확인 (GET /api/tags, 5초 제한) */
@Component
public class OllamaHealth {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    private final URI tagsUri;

    public OllamaHealth(@Value("${spring.ai.ollama.base-url}") String baseUrl) {
        this.tagsUri = URI.create(baseUrl.replaceAll("/+$", "") + "/api/tags");
    }

    public boolean isUp() {
        try {
            HttpRequest request = HttpRequest.newBuilder(tagsUri)
                    .timeout(TIMEOUT)
                    .header("ngrok-skip-browser-warning", "1")
                    .GET()
                    .build();
            return http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() == 200;
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return false;
        }
    }
}
