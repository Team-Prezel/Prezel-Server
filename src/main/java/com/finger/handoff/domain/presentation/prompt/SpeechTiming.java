package com.finger.handoff.domain.presentation.prompt;

import com.finger.handoff.domain.presentation.dto.PresentationDTO.WordAnalysisDetail;

import java.util.Comparator;
import java.util.List;

/** Gaps between words recognized by Azure. These do not identify breaths or their causes. */
public record SpeechTiming(int timedWordCount, int gapsAtLeast700Ms, Gap longestGap) {
    private static final long MIN_REPORTED_GAP_MS = 700;

    public record Gap(long startMs, long lengthMs, String afterWord, String beforeWord) { }

    public static SpeechTiming fromWords(List<WordAnalysisDetail> words) {
        var timed = words.stream()
                .filter(word -> word != null && !"Omission".equals(word.getStatus()))
                .filter(word -> word.getStartTimeMs() != null && word.getEndTimeMs() != null
                        && word.getStartTimeMs() >= 0 && word.getEndTimeMs() > word.getStartTimeMs())
                .sorted(Comparator.comparingLong(WordAnalysisDetail::getStartTimeMs))
                .toList();
        if (timed.size() < 2) return null;

        WordAnalysisDetail previous = timed.getFirst();
        int gaps = 0;
        Gap longest = null;
        for (var next : timed.subList(1, timed.size())) {
            long gapMs = next.getStartTimeMs() - previous.getEndTimeMs();
            if (gapMs >= MIN_REPORTED_GAP_MS) {
                gaps++;
                if (longest == null || gapMs > longest.lengthMs()) {
                    longest = new Gap(previous.getEndTimeMs(), gapMs, previous.getWord(), next.getWord());
                }
            }
            if (next.getEndTimeMs() >= previous.getEndTimeMs()) previous = next;
        }
        return new SpeechTiming(timed.size(), gaps, longest);
    }
}
