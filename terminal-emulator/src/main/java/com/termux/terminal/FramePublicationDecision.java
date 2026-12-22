package com.termux.terminal;

/** Decides whether a completed worker build contains new visible state. */
final class FramePublicationDecision {

    private FramePublicationDecision() {
    }

    static boolean shouldPublish(ScreenSnapshot candidate, ViewportLinkSnapshot candidateLinks,
                                 PromptMarksSnapshot candidateMarks, FrameDelta publishedFrame) {
        if (candidate == null || candidateLinks == null || candidateMarks == null) {
            throw new IllegalArgumentException("Candidate snapshots must not be null");
        }
        if (candidate.getUpdateKind() != FrameUpdateKind.UNCHANGED) {
            return true;
        }
        if (publishedFrame == null) {
            return true;
        }
        ScreenSnapshot published = publishedFrame.getTransportSnapshot();
        if (candidate.getSelectionRevision() != published.getSelectionRevision()
                || candidate.hasSelection() != published.hasSelection()) {
            return true;
        }
        return !candidateLinks.hasSameContent(publishedFrame.getViewportLinkSnapshot())
            || !candidateMarks.hasSameContent(publishedFrame.getPromptMarksSnapshot());
    }
}
