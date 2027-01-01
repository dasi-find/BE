package com.dasifind.backend.domain.searchcard.analysis.service;

import com.dasifind.backend.domain.searchcard.analysis.client.AiAnalysisClient;
import com.dasifind.backend.domain.searchcard.analysis.client.AiAnalysisClientReqDTO;
import com.dasifind.backend.domain.searchcard.analysis.client.AiAnalysisClientResDTO;
import com.dasifind.backend.domain.searchcard.analysis.dto.request.LostLocationReqDTO;
import com.dasifind.backend.domain.searchcard.analysis.dto.request.SearchCardAnalysisReqDTO;
import com.dasifind.backend.domain.searchcard.analysis.dto.response.SearchCardAnalysisResDTO;
import com.dasifind.backend.domain.searchcard.analysis.entity.SearchCardAnalysis;
import com.dasifind.backend.domain.searchcard.analysis.repository.SearchCardAnalysisRepository;
import com.dasifind.backend.domain.searchcard.image.entity.SearchCardImage;
import com.dasifind.backend.domain.searchcard.image.repository.SearchCardImageRepository;
import com.dasifind.backend.domain.searchcard.image.storage.ImageStorage;
import com.dasifind.backend.domain.searchcard.service.SearchCardWriteGuard;
import com.dasifind.backend.domain.user.repository.UserRepository;
import com.dasifind.backend.global.error.BusinessException;
import com.dasifind.backend.global.error.ErrorCode;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

@Service
public class SearchCardAnalysisService {

    private final SearchCardAnalysisRepository searchCardAnalysisRepository;
    private final SearchCardImageRepository searchCardImageRepository;
    private final UserRepository userRepository;
    private final ImageStorage imageStorage;
    private final AiAnalysisClient aiAnalysisClient;
    private final SearchCardWriteGuard writes;

    public SearchCardAnalysisService(
            SearchCardAnalysisRepository searchCardAnalysisRepository,
            SearchCardImageRepository searchCardImageRepository,
            UserRepository userRepository,
            ImageStorage imageStorage,
            AiAnalysisClient aiAnalysisClient,
            SearchCardWriteGuard writes
    ) {
        this.searchCardAnalysisRepository = searchCardAnalysisRepository;
        this.searchCardImageRepository = searchCardImageRepository;
        this.userRepository = userRepository;
        this.imageStorage = imageStorage;
        this.aiAnalysisClient = aiAnalysisClient;
        this.writes = writes;
    }

    public SearchCardAnalysisResDTO analyze(Long userId, SearchCardAnalysisReqDTO request) {
        validateUser(userId);
        validateRequest(request);

        var owned = request.imageIds().stream().map(id -> ownedImage(userId, id)).toList();
        List<AiAnalysisClientReqDTO.Image> images = Boolean.TRUE.equals(request.photoAnalysisConsent())
                ? owned.stream().map(this::resolveImage).toList() : List.of();
        AiAnalysisClientResDTO result = aiAnalysisClient.analyze(toClientRequest(request, images));
        validateResult(result);
        return save(userId, result);
    }

    public SearchCardAnalysisResDTO manual(Long userId, SearchCardAnalysisReqDTO request) {
        validateUser(userId);
        validateRequest(request);
        request.imageIds().forEach(imageId -> ownedImage(userId, imageId));

        return save(userId, new AiAnalysisClientResDTO(
                request.category().strip(),
                request.itemName().strip(),
                request.color().stream().map(String::strip).distinct().toList(),
                normalizeNullable(request.brand()),
                List.of(),
                null,
                manualFeatures(request.featureDescription()),
                "manual-v1"
        ));
    }

    // Match the text analyzer's 500-unit feature chunks, avoiding blank rows and split surrogate pairs.
    private List<String> manualFeatures(String description) {
        String text = description.strip().replaceAll("(?U)\\s{499,}", " ");
        List<String> features = new ArrayList<>();
        for (int start = 0; start < text.length();) {
            int end = Math.min(start + 500, text.length());
            if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) {
                end--;
            }
            features.add(text.substring(start, end));
            start = end;
        }
        return features;
    }

    private SearchCardAnalysisResDTO save(Long userId, AiAnalysisClientResDTO result) {
        SearchCardAnalysis analysis = SearchCardAnalysis.create(userId, result);
        return writes.saveForCurrentUser(userId, () ->
                SearchCardAnalysisResDTO.from(searchCardAnalysisRepository.saveAndFlush(analysis)));
    }

    private void validateUser(Long userId) {
        if (!userRepository.existsById(userId)) {
            throw new BusinessException(ErrorCode.INVALID_TOKEN);
        }
    }

    private void validateRequest(SearchCardAnalysisReqDTO request) {
        if (request.lostStartTime() != null
                && request.lostEndTime() != null
                && request.lostStartTime().isAfter(request.lostEndTime())) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST);
        }
        if (new HashSet<>(request.imageIds()).size() != request.imageIds().size()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST);
        }
    }

    private SearchCardImage ownedImage(Long userId, Long imageId) {
        SearchCardImage image = searchCardImageRepository.findById(imageId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
        if (!image.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }
        return image;
    }

    private AiAnalysisClientReqDTO.Image resolveImage(SearchCardImage image) {
        return new AiAnalysisClientReqDTO.Image(
                image.getId(),
                imageStorage.createDownloadUrl(image.getStorageKey()),
                image.getImageType()
        );
    }

    private AiAnalysisClientReqDTO toClientRequest(
            SearchCardAnalysisReqDTO request,
            List<AiAnalysisClientReqDTO.Image> images
    ) {
        LostLocationReqDTO location = request.lostLocation();
        return new AiAnalysisClientReqDTO(
                request.category(),
                request.itemName(),
                List.copyOf(request.color()),
                normalizeNullable(request.brand()),
                request.featureDescription(),
                images,
                request.lostDate(),
                request.lostStartTime(),
                request.lostEndTime(),
                new AiAnalysisClientReqDTO.Location(
                        location.placeName(),
                        location.address(),
                        location.latitude(),
                        location.longitude(),
                        normalizeNullable(location.description())
                )
        );
    }

    private void validateResult(AiAnalysisClientResDTO result) {
        if (result == null
                || isInvalidRequired(result.category(), 50)
                || isInvalidRequired(result.itemName(), 100)
                || isInvalidRequired(result.modelVersion(), 100)
                || isInvalidNullable(result.brand(), 100)
                || isInvalidNullable(result.ocrText(), 1000)
                || containsInvalidValue(result.colors(), 10, 50)
                || containsInvalidValue(result.materials(), 10, 50)
                || containsInvalidValue(result.features(), 20, 500)) {
            throw new BusinessException(ErrorCode.AI_ANALYSIS_FAILED);
        }
    }

    private boolean containsInvalidValue(List<String> values, int maxSize, int maxLength) {
        return values == null
                || values.size() > maxSize
                || values.stream().anyMatch(value -> isInvalidRequired(value, maxLength));
    }

    private boolean isInvalidRequired(String value, int maxLength) {
        return value == null || value.isBlank() || value.length() > maxLength;
    }

    private boolean isInvalidNullable(String value, int maxLength) {
        return value != null && value.length() > maxLength;
    }

    private String normalizeNullable(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }
}
