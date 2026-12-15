package ru.yjailbir.chatservice.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import ru.yjailbir.chatservice.config.ChatTopicProperties;
import ru.yjailbir.chatservice.dto.ChatMessage;
import ru.yjailbir.chatservice.dto.MessageType;
import ru.yjailbir.chatservice.dto.SessionStatus;
import ru.yjailbir.chatservice.dto.TopicStatus;
import ru.yjailbir.chatservice.entity.ChatMessageDocument;
import ru.yjailbir.chatservice.entity.ChatSessionDocument;
import ru.yjailbir.chatservice.repository.ChatMessageRepository;
import ru.yjailbir.chatservice.repository.ChatSessionRepository;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Service
@Slf4j
public class ChatTopicService {
    private static final int MAX_ATTEMPTS = 2;
    private static final int MAX_CONTEXT_LENGTH = 4000;
    private static final int MAX_TOPIC_LENGTH = 120;

    private final ChatTopicProperties properties;
    private final ChatSessionRepository sessionRepository;
    private final ChatMessageRepository messageRepository;
    private final ChatSessionService sessionService;
    private final YandexAiClient aiClient;
    private final TaskExecutor executor;
    private final Set<String> stopWords;
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();

    public ChatTopicService(ChatTopicProperties properties, ChatSessionRepository sessionRepository,
                            ChatMessageRepository messageRepository, ChatSessionService sessionService,
                            YandexAiClient aiClient, @Qualifier("chatTopicExecutor") TaskExecutor executor) {
        this.properties = properties;
        this.sessionRepository = sessionRepository;
        this.messageRepository = messageRepository;
        this.sessionService = sessionService;
        this.aiClient = aiClient;
        this.executor = executor;
        this.stopWords = properties.stopWords() == null ? Set.of() : properties.stopWords().stream()
                .map(ChatTopicService::normalize)
                .collect(Collectors.toUnmodifiableSet());
    }

    // Вызывается только после первого успешного insert сообщения, под монитором sessionService.
    public void onMessageSaved(ChatSessionDocument session, ChatMessage message) {
        if (!properties.configured() || session.getStatus() == SessionStatus.CLOSED ||
                session.getTopicStatus() != TopicStatus.PENDING || session.getTopicAttempts() >= MAX_ATTEMPTS ||
                session.getTopicGenerationAfter() != null || !session.getUserId().equals(message.sender()) ||
                message.type() == MessageType.SYSTEM || !isMeaningful(message.content())) {
            return;
        }
        try {
            session.setTopicStatus(TopicStatus.PENDING);
            session.setTopicContextStartAt(message.timestamp().truncatedTo(ChronoUnit.MILLIS));
            session.setTopicGenerationAfter(Instant.now().plusSeconds(1));
            sessionRepository.save(session);
        } catch (RuntimeException e) {
            // Ошибка постановки фоновой задачи не отменяет отправку сохранённого сообщения.
            log.warn("Не удалось запланировать генерацию темы чата {}", session.getId());
        }
    }

    boolean isMeaningful(String content) {
        if (content == null) {
            return false;
        }
        String text = content.strip();
        return text.length() >= 12 && text.codePoints().anyMatch(Character::isLetterOrDigit) &&
                !stopWords.contains(normalize(text));
    }

    private static String normalize(String text) {
        return text.toLowerCase(Locale.ROOT).replaceAll("(?U)[\\p{P}\\p{S}\\s]+", "");
    }

    @Scheduled(fixedDelay = 500, scheduler = "chatTopicScheduler")
    public void dispatchPendingTopics() {
        if (!properties.configured()) {
            return;
        }
        try {
            for (ChatSessionDocument session : sessionRepository
                    .findTop32ByTopicStatusAndTopicGenerationAfterLessThanEqualOrderByTopicGenerationAfterAsc(
                            TopicStatus.PENDING, Instant.now())) {
                String sessionId = session.getId();
                if (!inFlight.add(sessionId)) {
                    continue;
                }
                try {
                    executor.execute(() -> process(sessionId));
                } catch (TaskRejectedException e) {
                    inFlight.remove(sessionId);
                    // Все работники заняты. Задание остаётся в MongoDB до следующего прохода.
                    break;
                }
            }
        } catch (RuntimeException e) {
            log.warn("Не удалось получить ожидающие задачи генерации тем; будет повтор");
        }
    }

    private void process(String sessionId) {
        try {
            String context;
            synchronized (sessionService) {
                ChatSessionDocument session = loadPending(sessionId);
                if (session == null) {
                    return;
                }
                // После перезапуска исчерпанную попытку нельзя выполнить ещё раз.
                if (session.getTopicAttempts() >= MAX_ATTEMPTS) {
                    finish(session, null);
                    return;
                }
                context = collectContext(session);
                if (context.isBlank()) {
                    finish(session, null);
                    return;
                }
                session.setTopicAttempts(session.getTopicAttempts() + 1);
                sessionRepository.save(session);
            }

            // Сетевой вызов строго вне общей блокировки чатов.
            YandexAiClient.Result result = aiClient.generateTopic(context);
            String topic = normalizeTopic(result.topic());

            synchronized (sessionService) {
                ChatSessionDocument session = loadPending(sessionId);
                if (session == null) {
                    // Например, чат закрылся, пока Яндекс формировал ответ.
                    return;
                }
                if (topic != null) {
                    finish(session, topic);
                } else if (session.getTopicAttempts() < MAX_ATTEMPTS &&
                        (result.retryable() || !context.equals(collectContext(session)))) {
                    session.setTopicGenerationAfter(Instant.now().plusSeconds(1));
                    sessionRepository.save(session);
                } else {
                    finish(session, null);
                }
            }
        } catch (RuntimeException e) {
            // Невыполненное задание и счётчик остаются в БД; следующий проход восстановит работу.
            log.warn("Не удалось завершить обработку темы чата {}", sessionId);
        } finally {
            inFlight.remove(sessionId);
        }
    }

    private ChatSessionDocument loadPending(String sessionId) {
        return sessionService.getSessionById(sessionId)
                .filter(session -> session.getStatus() != SessionStatus.CLOSED &&
                        session.getTopicStatus() == TopicStatus.PENDING &&
                        session.getTopicGenerationAfter() != null &&
                        !session.getTopicGenerationAfter().isAfter(Instant.now()) &&
                        session.getTopicContextStartAt() != null)
                .orElse(null);
    }

    private String collectContext(ChatSessionDocument session) {
        List<ChatMessageDocument> messages = messageRepository
                .findTop20BySessionIdAndSenderAndTypeInAndTimestampGreaterThanEqualAndContentIsNotNullOrderByTimestampAsc(
                        session.getId(), session.getUserId(), List.of(MessageType.TEXT, MessageType.FILE),
                        session.getTopicContextStartAt());
        String context = messages.stream()
                .map(ChatMessageDocument::getContent)
                .filter(content -> content != null && !content.isBlank())
                .map(String::strip)
                .collect(Collectors.joining("\n"));
        if (context.length() <= MAX_CONTEXT_LENGTH) {
            return context;
        }
        int end = MAX_CONTEXT_LENGTH;
        if (Character.isHighSurrogate(context.charAt(end - 1))) {
            end--;
        }
        return context.substring(0, end);
    }

    static String normalizeTopic(String value) {
        if (value == null || value.isBlank() || value.contains("\n") || value.contains("\r")) {
            return null;
        }
        String topic = value.strip().replaceAll("^[«„“\"']+|[»”\"'.!?]+$", "")
                .strip().replaceAll("(?U)\\s+", " ");
        int words = topic.split(" ").length;
        if (topic.isBlank() || topic.length() > MAX_TOPIC_LENGTH ||
                !topic.codePoints().anyMatch(cp -> Character.isLetter(cp) &&
                        Character.UnicodeScript.of(cp) == Character.UnicodeScript.CYRILLIC) ||
                (!topic.equalsIgnoreCase("Новый чат") && (words < 3 || words > 6))) {
            return null;
        }
        return topic;
    }

    private void finish(ChatSessionDocument session, String topic) {
        session.setTopic(topic);
        session.setTopicStatus(topic == null ? TopicStatus.FAILED : TopicStatus.READY);
        session.setTopicGenerationAfter(null);
        session.setTopicContextStartAt(null);
        sessionRepository.save(session);
        sessionService.publishTopic(session);
    }
}
