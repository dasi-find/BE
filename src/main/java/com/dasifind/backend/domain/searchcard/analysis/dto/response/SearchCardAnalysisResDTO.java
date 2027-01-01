package com.dasifind.backend.domain.searchcard.analysis.dto.response;

import com.dasifind.backend.domain.searchcard.analysis.entity.SearchCardAnalysis;

import java.util.List;

public record SearchCardAnalysisResDTO(
        Long analysisId,
        String category,
        String itemName,
        List<String> colors,
        String brand,
        List<String> materials,
        String ocrText,
        List<String> features,
        String modelVersion,
        boolean photoAnalysisConsentSupported
) {
    public static SearchCardAnalysisResDTO from(SearchCardAnalysis analysis) {
        return new SearchCardAnalysisResDTO(
                analysis.getId(),
                analysis.getCategory(),
                analysis.getItemName(),
                List.copyOf(analysis.getColors()),
                analysis.getBrand(),
                List.copyOf(analysis.getMaterials()),
                analysis.getOcrText(),
                List.copyOf(analysis.getFeatures()),
                analysis.getModelVersion(),
                true
        );
    }
}
