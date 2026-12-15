package ru.yjailbir.chatservice.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration
@EnableConfigurationProperties(ChatTopicProperties.class)
public class ChatTopicConfig {
    @Bean
    public ThreadPoolTaskScheduler chatTopicScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("chat-topic-dispatch-");
        return scheduler;
    }

    @Bean
    public ThreadPoolTaskExecutor chatTopicExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(4);
        // Очередь уже хранится в MongoDB, не дублируем её в памяти процесса.
        executor.setQueueCapacity(0);
        executor.setThreadNamePrefix("chat-topic-worker-");
        return executor;
    }
}
