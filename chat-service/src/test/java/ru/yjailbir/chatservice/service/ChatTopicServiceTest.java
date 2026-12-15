package ru.yjailbir.chatservice.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.TaskExecutor;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatTopicServiceTest {
    private static final String REQUEST = "Забронируй столик в ресторане";
    private static final String TOPIC = "Бронирование столика в ресторане";
    private final ChatTopicProperties properties = new ChatTopicProperties(
            true, "key", "folder", List.of("привет", "здравствуйте", "добрый вечер"));
    private final ChatSessionRepository sessionRepository = mock(ChatSessionRepository.class);
    private final ChatMessageRepository messageRepository = mock(ChatMessageRepository.class);
    private final ChatSessionService sessionService = mock(ChatSessionService.class);
    private final YandexAiClient client = mock(YandexAiClient.class);
    private final List<ChatMessageDocument> history = new ArrayList<>();
    private ChatTopicService service;
    private ChatSessionDocument session;

    @BeforeEach
    void setUp() {
        service = newService(Runnable::run);
        session = ChatSessionDocument.builder().id("session-1").userId("client")
                .status(SessionStatus.WAITING).build();
        when(sessionService.getSessionById("session-1")).thenReturn(Optional.of(session));
        when(sessionRepository.findTop32ByTopicStatusAndTopicGenerationAfterLessThanEqualOrderByTopicGenerationAfterAsc(
                eq(TopicStatus.PENDING), any())).thenAnswer(invocation ->
                session.getTopicStatus() == TopicStatus.PENDING && session.getTopicGenerationAfter() != null &&
                        !session.getTopicGenerationAfter().isAfter(invocation.getArgument(1, Instant.class))
                        ? List.of(session) : List.of());
        when(messageRepository
                .findTop20BySessionIdAndSenderAndTypeInAndTimestampGreaterThanEqualAndContentIsNotNullOrderByTimestampAsc(
                        eq("session-1"), eq("client"), eq(List.of(MessageType.TEXT, MessageType.FILE)), any()))
                .thenAnswer(invocation -> List.copyOf(history));
    }

    @Test
    void onlyMeaningfulClientTextTriggersGeneration() {
        assertThat(service.isMeaningful("ЗДРАВСТВУЙТЕ!!!")).isFalse();
        assertThat(service.isMeaningful("Добрый вечер!!!")).isFalse();
        assertThat(service.isMeaningful("😀😀😀😀😀😀😀")).isFalse();
        assertThat(service.isMeaningful("Хочу такси")).isFalse();
        assertThat(service.isMeaningful(REQUEST)).isTrue();
        service.onMessageSaved(session, message("operator", REQUEST, MessageType.TEXT));
        service.onMessageSaved(session, message("client", null, MessageType.FILE));
        service.onMessageSaved(session, message("SYSTEM", REQUEST, MessageType.SYSTEM));
        verify(sessionRepository, never()).save(any());
        service.onMessageSaved(session, message("client", REQUEST, MessageType.FILE));
        assertThat(session.getTopicGenerationAfter()).isAfter(Instant.now());
        assertThat(session.getTopicAttempts()).isZero();
        verify(sessionRepository).save(session);
        verifyNoInteractions(client);
    }

    @Test
    void sendsCombinedContextAndNeverCallsAgainAfterSuccess() {
        enqueue();
        history.add(ChatMessageDocument.from(message("client", "На пятницу", MessageType.TEXT)));
        when(client.generateTopic(REQUEST + "\nНа пятницу")).thenAnswer(invocation -> {
            assertThat(Thread.holdsLock(sessionService)).isFalse();
            assertThat(session.getTopicAttempts()).isEqualTo(1);
            return new YandexAiClient.Result("«" + TOPIC + "».", false);
        });
        dispatchDue();
        assertThat(session.getTopic()).isEqualTo(TOPIC);
        assertThat(session.getTopicStatus()).isEqualTo(TopicStatus.READY);
        assertThat(session.getTopicGenerationAfter()).isNull();
        verify(sessionService).publishTopic(session);
        service.onMessageSaved(session, message("client", "Забронируй другой ресторан", MessageType.TEXT));
        service.dispatchPendingTopics();
        verify(client, times(1)).generateTopic(anyString());
    }

    @Test
    void retriesTemporaryFailureOnceWithoutNewMessage() {
        enqueue();
        when(client.generateTopic(REQUEST)).thenReturn(new YandexAiClient.Result(null, true),
                new YandexAiClient.Result(null, true));
        dispatchDue();
        assertThat(session.getTopicStatus()).isEqualTo(TopicStatus.PENDING);
        assertThat(session.getTopicAttempts()).isEqualTo(1);
        dispatchDue();
        assertThat(session.getTopicAttempts()).isEqualTo(2);
        assertThat(session.getTopicStatus()).isEqualTo(TopicStatus.FAILED);
        assertThat(session.getTopic()).isNull();
        service.onMessageSaved(session, message("client", REQUEST, MessageType.TEXT));
        service.dispatchPendingTopics();
        verify(client, times(2)).generateTopic(REQUEST);
        verify(sessionService).publishTopic(session);
    }

    @Test
    void invalidResponseCanBeRetriedWithNewTextOnly() {
        enqueue();
        when(client.generateTopic(REQUEST)).thenAnswer(invocation -> {
            history.add(ChatMessageDocument.from(message("client", "На пятницу", MessageType.TEXT)));
            return new YandexAiClient.Result(null, false);
        });
        when(client.generateTopic(REQUEST + "\nНа пятницу")).thenReturn(new YandexAiClient.Result(TOPIC, false));
        dispatchDue();
        dispatchDue();
        assertThat(session.getTopicStatus()).isEqualTo(TopicStatus.READY);
        assertThat(session.getTopicAttempts()).isEqualTo(2);
    }

    @Test
    void invalidResponseWithoutNewTextFails() {
        enqueue();
        when(client.generateTopic(REQUEST)).thenReturn(new YandexAiClient.Result(" ", false));
        dispatchDue();
        assertThat(session.getTopicStatus()).isEqualTo(TopicStatus.FAILED);
        assertThat(session.getTopicAttempts()).isEqualTo(1);
        verify(sessionService).publishTopic(session);
    }

    @Test
    void ignoresLateResponseAfterClosure() {
        enqueue();
        when(client.generateTopic(REQUEST)).thenAnswer(invocation -> {
            session.setStatus(SessionStatus.CLOSED);
            session.setTopicStatus(TopicStatus.FAILED);
            session.setTopicGenerationAfter(null);
            return new YandexAiClient.Result(TOPIC, false);
        });
        dispatchDue();
        assertThat(session.getTopic()).isNull();
        assertThat(session.getTopicStatus()).isEqualTo(TopicStatus.FAILED);
        verify(sessionService, never()).publishTopic(any());
    }

    @Test
    void dispatcherDoesNotEnqueueSameSessionTwiceAndRecoversExhaustedAttempts() {
        List<Runnable> tasks = new ArrayList<>();
        service = newService(tasks::add);
        enqueue();
        session.setTopicGenerationAfter(Instant.now().minusSeconds(1));
        session.setTopicAttempts(2);
        service.dispatchPendingTopics();
        service.dispatchPendingTopics();
        assertThat(tasks).hasSize(1);
        tasks.getFirst().run();
        assertThat(session.getTopicStatus()).isEqualTo(TopicStatus.FAILED);
        verifyNoInteractions(client);
    }

    @Test
    void legacyTopicStatusDependsOnSessionStatus() {
        assertThat(session.getTopicStatus()).isEqualTo(TopicStatus.PENDING);
        session.setStatus(SessionStatus.CLOSED);
        assertThat(session.getTopicStatus()).isEqualTo(TopicStatus.FAILED);
    }

    private ChatTopicService newService(TaskExecutor executor) {
        return new ChatTopicService(properties, sessionRepository, messageRepository, sessionService, client, executor);
    }

    private void enqueue() {
        ChatMessage message = message("client", REQUEST, MessageType.TEXT);
        history.add(ChatMessageDocument.from(message));
        service.onMessageSaved(session, message);
    }

    private void dispatchDue() {
        session.setTopicGenerationAfter(Instant.now().minusSeconds(1));
        service.dispatchPendingTopics();
    }

    private ChatMessage message(String sender, String content, MessageType type) {
        return new ChatMessage(UUID.randomUUID().toString(), "session-1", sender, content, type, List.of(), Instant.now());
    }
}
