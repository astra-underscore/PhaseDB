package com.phase.db.model;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;
import java.io.IOException;

/**
 * Serializes a {@link SubscriptPath} as a JSON object map key, by delegating
 * to {@link SubscriptPathCodec#encode}. Jackson map keys must be plain
 * strings; {@link SubscriptPathKeyDeserializer} inverts this via
 * {@link SubscriptPathCodec#decode}.
 */
public final class SubscriptPathKeySerializer extends JsonSerializer<SubscriptPath> {
    @Override
    public void serialize(SubscriptPath value, JsonGenerator gen,
                           SerializerProvider serializers) throws IOException {
        gen.writeFieldName(SubscriptPathCodec.encode(value));
    }
}
