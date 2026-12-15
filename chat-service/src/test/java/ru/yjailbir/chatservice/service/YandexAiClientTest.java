package ru.yjailbir.chatservice.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import ru.yjailbir.chatservice.config.ChatTopicProperties;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class YandexAiClientTest {
    private static final String URL = "https://ai.api.cloud.yandex.net/v1/chat/completions";
    private MockRestServiceServer server;
    private YandexAiClient client;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        client = new YandexAiClient(new ChatTopicProperties(true, "test-key", "test-folder", List.of()), builder);
    }

    @Test
    void usesOpenAiCompatibleEndpointAndDisablesProviderLogging() {
        server.expect(requestTo(URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Api-Key test-key"))
                .andExpect(header("OpenAI-Project", "test-folder"))
                .andExpect(header("x-data-logging-enabled", "false"))
                .andExpect(jsonPath("$.model").value("gpt://test-folder/aliceai-llm-flash"))
                .andExpect(jsonPath("$.max_tokens").value(20))
                .andExpect(jsonPath("$.temperature").value(0.2))
                .andExpect(jsonPath("$.stream").value(false))
                .andExpect(jsonPath("$.messages[0].role").value("system"))
                .andExpect(jsonPath("$.messages[1].content").value("Забронируй столик в ресторане"))
                .andRespond(withSuccess("""
                        {"choices":[{"message":{"role":"assistant","content":"Бронирование столика в ресторане"},"finish_reason":"stop"}]}
                        """, MediaType.APPLICATION_JSON));

        assertThat(client.generateTopic("Забронируй столик в ресторане"))
                .isEqualTo(new YandexAiClient.Result("Бронирование столика в ресторане", false));
        server.verify();
    }

    @Test
    void rateLimitIsRetryable() {
        server.expect(requestTo(URL)).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        assertThat(client.generateTopic("Запрос")).isEqualTo(new YandexAiClient.Result(null, true));
        server.verify();
    }

    @Test
    void truncatedCompletionIsNotAccepted() {
        server.expect(requestTo(URL)).andRespond(withSuccess("""
                {"choices":[{"message":{"content":"Бронирование столика в"},"finish_reason":"length"}]}
                """, MediaType.APPLICATION_JSON));
        assertThat(client.generateTopic("Запрос")).isEqualTo(new YandexAiClient.Result(null, false));
        server.verify();
    }

    @Test
    void invalidCredentialsAreNotTransient() {
        server.expect(requestTo(URL)).andRespond(withStatus(HttpStatus.UNAUTHORIZED));
        assertThat(client.generateTopic("Запрос")).isEqualTo(new YandexAiClient.Result(null, false));
        server.verify();
    }
}
