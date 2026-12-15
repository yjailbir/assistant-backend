package ru.yjailbir.chatservice.entity;

import lombok.*;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;
import ru.yjailbir.chatservice.dto.SessionStatus;
import ru.yjailbir.chatservice.dto.TopicStatus;

import java.time.Instant;

@Document(collection = "chat_sessions")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ChatSessionDocument {
    @Id
    private String id;

    @Indexed
    private String userId;

    @Indexed
    private String executorId;

    @Indexed
    private String clientRequestId;

    private SessionStatus status;

    private Instant createdAt;

    private Instant queuedAt;

    private Instant closedAt;

    private String closedBy;

    private boolean completionPending;

    private String closureMessageId;

    private String closureComment;

    private String topic;
    private TopicStatus topicStatus;
    private int topicAttempts;
    private Instant topicContextStartAt;

    @Indexed
    private Instant topicGenerationAfter;

    // Старые документы не требуют массовой миграции или генерации задним числом.
    public TopicStatus getTopicStatus() {
        if (topicStatus != null) {
            return topicStatus;
        }
        return status == SessionStatus.CLOSED ? TopicStatus.FAILED : TopicStatus.PENDING;
    }
}
