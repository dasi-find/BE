package com.dasifind.backend.domain.user.dto.request;

import com.fasterxml.jackson.annotation.JsonCreator;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import tools.jackson.databind.JsonNode;

public record WithdrawalReqDTO(
        @NotBlank @Size(max = 64) String password,
        @NotNull @AssertTrue Boolean confirmed
) {
    // Only a JSON boolean can express explicit consent. Do not coerce "true" or 1.
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static WithdrawalReqDTO parse(JsonNode body) {
        var password = body.path("password");
        var confirmed = body.path("confirmed");
        if ((!password.isMissingNode() && !password.isNull() && !password.isString())
                || (!confirmed.isMissingNode() && !confirmed.isNull() && !confirmed.isBoolean())) {
            throw new IllegalArgumentException("Invalid withdrawal request");
        }
        return new WithdrawalReqDTO(password.isString() ? password.stringValue() : null,
                confirmed.isBoolean() ? confirmed.booleanValue() : null);
    }

    @Override
    public String toString() {
        return "WithdrawalReqDTO[redacted]";
    }
}
