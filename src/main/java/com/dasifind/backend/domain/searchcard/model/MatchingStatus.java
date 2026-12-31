package com.dasifind.backend.domain.searchcard.model;

/** User-visible result, independent of whether a card is still searching for future items. */
public enum MatchingStatus {
    QUEUED, RUNNING, FAILED, COMPLETED, NO_CANDIDATES, INACTIVE, UNKNOWN;

    public enum State { QUEUED, RUNNING, FAILED, COMPLETED }

    public static MatchingStatus of(State initial, State refresh, boolean hasCandidates) {
        if (initial == State.RUNNING || refresh == State.RUNNING) return RUNNING;
        if (initial == State.FAILED || refresh == State.FAILED) return FAILED;
        if (initial == State.QUEUED || refresh == State.QUEUED) return QUEUED;
        if (hasCandidates) return COMPLETED;
        // Older cards with no comparison history cannot be assumed to have finished.
        return initial == State.COMPLETED || refresh == State.COMPLETED ? NO_CANDIDATES : UNKNOWN;
    }
}
