package com.dasifind.backend.domain.searchcard.dto.request;

import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

/** Do not coerce "true", 1 or other non-boolean input into permission to process a photo. */
public class PhotoAnalysisConsentDeserializer extends ValueDeserializer<Boolean> {
    @Override
    public Boolean deserialize(JsonParser parser, DeserializationContext context) {
        return switch (parser.currentToken()) {
            case VALUE_TRUE -> true;
            case VALUE_FALSE -> false;
            default -> context.reportInputMismatch(Boolean.class, "Expected boolean photoAnalysisConsent");
        };
    }
}
