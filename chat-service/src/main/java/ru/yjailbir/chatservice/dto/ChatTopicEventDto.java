package ru.yjailbir.chatservice.dto;

import io.swagger.v3.oas.annotations.media.Schema;

public record ChatTopicEventDto(
        String sessionId,
        @Schema(types = {"string", "null"})
        String topic,
        TopicStatus topicStatus
) {
}
