package com.dasifind.backend.domain.candidate.dto.response;

import com.dasifind.backend.domain.candidate.entity.Candidate;

/** Navigation for an old link, without disclosing details of a withdrawn assessment. */
public record CandidateContextResDTO(Long searchCardId, Status status) {
    public enum Status { AVAILABLE, CUSTODY_ENDED, OUTDATED }

    public static CandidateContextResDTO from(Candidate candidate) {
        Long cardId = candidate.getSearchCard().getId();
        if (candidate.getPoliceItem().isCustodyEnded()) {
            return new CandidateContextResDTO(cardId, Status.CUSTODY_ENDED);
        }
        return new CandidateContextResDTO(cardId, candidate.isCurrentAssessment() ? Status.AVAILABLE : Status.OUTDATED);
    }
}
