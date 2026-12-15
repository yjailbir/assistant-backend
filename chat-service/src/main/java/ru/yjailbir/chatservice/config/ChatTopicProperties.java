package ru.yjailbir.chatservice.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

@ConfigurationProperties(prefix = "chat.topic")
public record ChatTopicProperties(
        boolean enabled,
        String apiKey,
        String folderId,
        List<String> stopWords
) {
    public boolean configured() {
        return enabled && apiKey != null && !apiKey.isBlank() && folderId != null && !folderId.isBlank();
    }
}
