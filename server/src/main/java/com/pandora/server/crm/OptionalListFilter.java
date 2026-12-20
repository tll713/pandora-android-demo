package com.pandora.server.crm;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.BeanProperty;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.deser.ContextualDeserializer;

import java.io.IOException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;

/** Only for optional CRM list filters. Older APKs send "" for the "all" option. */
public final class OptionalListFilter extends JsonDeserializer<Object> implements ContextualDeserializer {
    private final Class<?> type;

    public OptionalListFilter() { this(null); }
    private OptionalListFilter(Class<?> type) { this.type = type; }

    @Override
    public JsonDeserializer<?> createContextual(DeserializationContext context, BeanProperty property) {
        return new OptionalListFilter(property.getType().getRawClass());
    }

    @Override
    public Object deserialize(JsonParser parser, DeserializationContext context) throws IOException {
        if (!parser.hasToken(JsonToken.VALUE_STRING)) return context.reportInputMismatch(type, "筛选条件应为文本");
        String value = parser.getText();
        if (value.isEmpty()) return null;
        if (type == LocalDate.class) {
            try {
                return LocalDate.parse(value);
            } catch (DateTimeParseException invalid) {
                return context.reportInputMismatch(type, "筛选日期无效");
            }
        }
        for (Object option : type.getEnumConstants()) {
            if (((Enum<?>) option).name().equals(value)) return option;
        }
        return context.reportInputMismatch(type, "筛选选项无效");
    }
}
