package com.phase.db.model;

import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.KeyDeserializer;

/** Inverts {@link SubscriptPathKeySerializer} via {@link SubscriptPathCodec#decode}. */
public final class SubscriptPathKeyDeserializer extends KeyDeserializer {
    @Override
    public SubscriptPath deserializeKey(String key, DeserializationContext ctxt) {
        return SubscriptPathCodec.decode(key);
    }
}
