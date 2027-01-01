package com.dasifind.backend.domain.searchcard.dto.request;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PastOrPresent;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

public record SearchCardUpdateReqDTO(
        @NotNull @Positive Long analysisId,
        @NotBlank @Size(max = 50) String category,
        @NotBlank @Size(max = 100) String itemName,
        @NotNull @Size(max = 10) List<@NotBlank @Size(max = 50) String> color,
        @Size(max = 100) String brand,
        @Size(max = 100) String material,
        @NotBlank @Size(max = 2000) String featureDescription,
        @NotNull @PastOrPresent LocalDate lostDate,
        LocalTime lostStartTime,
        LocalTime lostEndTime,
        @NotNull @Valid SearchCardLostLocationReqDTO lostLocation,
        @Size(max = 5) List<@NotNull @Positive Long> imageIds,
        @JsonDeserialize(using = PhotoAnalysisConsentDeserializer.class) Boolean photoAnalysisConsent,
        @Positive Long expectedAnalysisId
) {
}
