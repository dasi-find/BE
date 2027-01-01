package com.dasifind.backend.domain.searchcard.service;

import com.dasifind.backend.domain.candidate.matching.CardMatching;
import com.dasifind.backend.domain.searchcard.analysis.entity.SearchCardAnalysis;
import com.dasifind.backend.domain.searchcard.analysis.repository.SearchCardAnalysisRepository;
import com.dasifind.backend.domain.searchcard.dto.request.SearchCardLostLocationReqDTO;
import com.dasifind.backend.domain.searchcard.dto.request.SearchCardUpdateReqDTO;
import com.dasifind.backend.domain.searchcard.dto.response.SearchCardUpdateResDTO;
import com.dasifind.backend.domain.searchcard.entity.LostLocation;
import com.dasifind.backend.domain.searchcard.entity.SearchCard;
import com.dasifind.backend.domain.searchcard.image.entity.SearchCardImage;
import com.dasifind.backend.domain.searchcard.image.entity.SearchCardImageDeletionTask;
import com.dasifind.backend.domain.searchcard.image.repository.SearchCardImageDeletionTaskRepository;
import com.dasifind.backend.domain.searchcard.image.repository.SearchCardImageRepository;
import com.dasifind.backend.domain.searchcard.repository.LostLocationRepository;
import com.dasifind.backend.domain.searchcard.repository.SearchCardRepository;
import com.dasifind.backend.domain.user.repository.UserRepository;
import com.dasifind.backend.global.error.BusinessException;
import com.dasifind.backend.global.error.ErrorCode;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;

@Service
public class SearchCardUpdateService {

    private final SearchCardRepository searchCardRepository;
    private final LostLocationRepository lostLocationRepository;
    private final SearchCardAnalysisRepository searchCardAnalysisRepository;
    private final UserRepository userRepository;
    private final CardMatching matching;
    private final SearchCardImageRepository images;
    private final SearchCardImageDeletionTaskRepository deletions;

    public SearchCardUpdateService(
            SearchCardRepository searchCardRepository,
            LostLocationRepository lostLocationRepository,
            SearchCardAnalysisRepository searchCardAnalysisRepository,
            UserRepository userRepository,
            CardMatching matching,
            SearchCardImageRepository images,
            SearchCardImageDeletionTaskRepository deletions
    ) {
        this.searchCardRepository = searchCardRepository;
        this.lostLocationRepository = lostLocationRepository;
        this.searchCardAnalysisRepository = searchCardAnalysisRepository;
        this.userRepository = userRepository;
        this.matching = matching;
        this.images = images;
        this.deletions = deletions;
    }

    @Transactional
    public SearchCardUpdateResDTO update(
            Long userId,
            Long searchCardId,
            SearchCardUpdateReqDTO request
    ) {
        validateUser(userId);
        validateRequest(request);

        SearchCard searchCard = searchCardRepository.findByIdForUpdate(searchCardId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
        validateOwner(userId, searchCard);
        Long previousAnalysisId = searchCard.getAnalysisId();
        if (request.expectedAnalysisId() != null && !request.expectedAnalysisId().equals(previousAnalysisId)) {
            throw new BusinessException(ErrorCode.DUPLICATE_REQUEST);
        }
        LocalDateTime now = LocalDateTime.now();
        validateStatus(searchCard, now);
        validateAnalysis(userId, request.analysisId());

        LostLocation lostLocation = lostLocationRepository.findBySearchCardId(searchCardId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
        if (request.imageIds() != null) {
            replaceImages(userId, searchCardId, request.imageIds());
        }
        // An omitted selection may preserve permission, never grant it for unseen attachments.
        boolean consent = Boolean.TRUE.equals(request.photoAnalysisConsent())
                && (request.imageIds() == null
                    ? searchCard.isPhotoAnalysisConsent() && images.existsBySearchCardId(searchCardId)
                    : !request.imageIds().isEmpty());
        searchCard.setPhotoAnalysisConsent(consent);
        updateSearchCard(searchCard, request, now);
        updateLostLocation(lostLocation, request.lostLocation(), now);
        searchCardRepository.flush();
        searchCardAnalysisRepository.deleteById(previousAnalysisId);

        boolean scheduled = matching.request(searchCard);
        return SearchCardUpdateResDTO.from(searchCard, scheduled);
    }

    // The card is already locked. An explicit empty selection removes all its images.
    private void replaceImages(Long userId, Long cardId, List<Long> ids) {
        if (new HashSet<>(ids).size() != ids.size()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST);
        }
        List<SearchCardImage> selected = ids.isEmpty() ? List.of() : images.findAllByIdInOrderByIdAsc(ids);
        if (selected.size() != ids.size()) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        if (selected.stream().anyMatch(image -> !userId.equals(image.getUserId()))) {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }
        if (selected.stream().anyMatch(image ->
                image.getSearchCardId() != null && !cardId.equals(image.getSearchCardId()))) {
            throw new BusinessException(ErrorCode.DUPLICATE_REQUEST);
        }

        List<SearchCardImage> removed = images.findForUpdateBySearchCardIdOrderByIdAsc(cardId).stream()
                .filter(image -> !ids.contains(image.getId()))
                .toList();
        selected.stream()
                .filter(image -> image.getSearchCardId() == null)
                .forEach(image -> image.attachTo(cardId));
        deletions.saveAll(removed.stream()
                .map(image -> SearchCardImageDeletionTask.create(image.getStorageKey()))
                .toList());
        images.deleteAll(removed);
    }

    private void validateUser(Long userId) {
        if (!userRepository.existsById(userId)) {
            throw new BusinessException(ErrorCode.INVALID_TOKEN);
        }
    }

    private void validateOwner(Long userId, SearchCard searchCard) {
        if (!searchCard.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }
    }

    private void validateStatus(SearchCard searchCard, LocalDateTime now) {
        if (!searchCard.isActiveAt(now)) {
            throw new BusinessException(ErrorCode.INVALID_SEARCH_CARD_STATUS);
        }
    }

    private void validateAnalysis(Long userId, Long analysisId) {
        SearchCardAnalysis analysis = searchCardAnalysisRepository.findByIdForUpdate(analysisId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
        if (!analysis.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }
        if (searchCardRepository.existsByAnalysisId(analysisId)) {
            throw new BusinessException(ErrorCode.DUPLICATE_REQUEST);
        }
    }

    private void validateRequest(SearchCardUpdateReqDTO request) {
        if (request.lostStartTime() != null
                && request.lostEndTime() != null
                && request.lostStartTime().isAfter(request.lostEndTime())) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST);
        }
        List<String> normalizedColors = request.color().stream()
                .map(String::trim)
                .toList();
        if (new HashSet<>(normalizedColors).size() != normalizedColors.size()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST);
        }
    }

    private void updateSearchCard(
            SearchCard searchCard,
            SearchCardUpdateReqDTO request,
            LocalDateTime now
    ) {
        searchCard.update(
                request.analysisId(),
                request.category().trim(),
                request.itemName().trim(),
                request.color().stream().map(String::trim).toList(),
                normalizeNullable(request.brand()),
                normalizeNullable(request.material()),
                request.featureDescription().trim(),
                request.lostDate(),
                request.lostStartTime(),
                request.lostEndTime(),
                now
        );
    }

    private void updateLostLocation(
            LostLocation lostLocation,
            SearchCardLostLocationReqDTO request,
            LocalDateTime now
    ) {
        lostLocation.update(
                request.placeName().trim(),
                request.address().trim(),
                request.latitude(),
                request.longitude(),
                normalizeNullable(request.description()),
                now
        );
    }

    private String normalizeNullable(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }
}
