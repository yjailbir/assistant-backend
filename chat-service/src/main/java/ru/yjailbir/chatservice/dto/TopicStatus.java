package ru.yjailbir.chatservice.dto;

import com.fasterxml.jackson.annotation.JsonValue;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.Locale;

@Schema(allowableValues = {"pending", "ready", "failed"})
public enum TopicStatus {
    PENDING,
    READY,
    FAILED;

    @JsonValue
    public String value() {
        return name().toLowerCase(Locale.ROOT);
    }
}
