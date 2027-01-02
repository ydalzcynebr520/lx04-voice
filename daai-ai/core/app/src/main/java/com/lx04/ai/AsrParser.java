package com.lx04.ai;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Mico logs contain multiple ASR representations. Only TtsCard emits our final. */
public class AsrParser {
    private static final Pattern P_TTSCARD_ASR = Pattern.compile("\\[TtsCard\\]:\\s*onAsrResult=(.+?)\\s*$");
    private static final Pattern HEADER = Pattern.compile(
            "^(\\d{9,12})\\.(\\d{3})\\d*\\s+(\\d+)\\s+\\d+\\s+[VDIWEF]\\s+MICO\\.(?:cap|speech)\\s*:");

    static boolean fromMico(String line, String pid) {
        if (line == null || pid == null || pid.isEmpty()) return false;
        Matcher m = HEADER.matcher(line);
        return m.find() && pid.equals(m.group(3));
    }

    // With -T 1, reconnect can replay the last event long after it was processed.
    static final class Cursor {
        private long last = -1;
        private final java.util.Set<Integer> events = new java.util.HashSet<>();

        synchronized boolean accept(String line, String pid, long since) {
            if (!fromMico(line, pid)) return false;
            Matcher m = HEADER.matcher(line);
            if (!m.find()) return false;
            long when = Long.parseLong(m.group(1)) * 1000L + Integer.parseInt(m.group(2));
            if (when < since || when < last) return false;
            if (when != last) { events.clear(); last = when; }
            return events.size() < 128 && events.add(line.hashCode());
        }
    }

    public static String parseFinal(String line) {
        if (line == null) return null;
        // ONLY [TtsCard]: onAsrResult= is the authoritative final ASR hook.
        // The same utterance is also logged as Aivs RecognizeResult MSG_ASR_FINAL_RESULT and
        // parsed JSON; consuming those too produced 2-3 duplicate ASR finals per sentence
        // (seen in diag as "duplicate ASR ignored"), which could start a second AI turn or
        // double-arm the follow-up mic. AsrTtsCard.onAsrResult is always logged in lab mode.
        if (line.contains("onAsrResult=") && !line.contains("onAsrPartialResult=")) {
            Matcher tm = P_TTSCARD_ASR.matcher(line);
            if (tm.find()) {
                String t = tm.group(1).trim();
                if (!t.isEmpty() && !"null".equals(t)) return clean(t);
            }
        }
        return null;
    }

    /**
     * Exact TTS text accepted by stock SpeechManager:
     *   "[SpeechManager]:ttsRequest.content=深度思考中......"
     * Used to distinguish our thinking placeholder from the real reply in TTS start/finish logs.
     */
    public static String parseTtsRequestContent(String line) {
        if (line == null) return null;
        int idx = line.indexOf("[SpeechManager]:");
        if (idx < 0) return null;
        String field = line.substring(idx + "[SpeechManager]:".length()).trim();
        if (!field.startsWith("ttsRequest.content=")) return null;
        String s = field.substring("ttsRequest.content=".length()).trim();
        return s.isEmpty() ? null : s;
    }

    public static boolean isThinkingPlaceholder(String ttsText) {
        if (ttsText == null) return false;
        String n = normalizeSpeech(ttsText);
        return !n.isEmpty() && n.equals("深度思考中");
    }

    /** Loose comparison of TTS request text and our AI reply (stock may drop punctuation/mark). */
    public static boolean matchesReply(String ttsText, String reply) {
        if (ttsText == null || reply == null) return false;
        String a = normalizeSpeech(ttsText);
        String b = normalizeSpeech(reply);
        if (a.isEmpty() || b.isEmpty()) return false;
        // Short replies such as "好" must match in full. A long request can be
        // cut off by logcat, or split at a newline in the original answer.
        return a.equals(b) || (a.length() >= 24 && b.startsWith(a))
                || (reply.contains("\n") && a.equals(normalizeSpeech(reply.substring(0, reply.indexOf('\n')))));
    }

    public static String normalizeSpeech(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetterOrDigit(c)) sb.append(Character.toLowerCase(c));
        }
        return sb.toString();
    }

    /** True for MicoLauncher speech log lines emitted as soon as a local wake word is detected. */
    public static boolean isWakeupLine(String line) {
        if (line == null) return false;
        // [TtsCard]: onWakeup is also emitted by our programmatic continuous follow-up
        // (AsrTtsCard.onWakeup(false,false), isVoiceWakeup=false). Only a real voice wake
        // (isVoiceWakeup=true) should interrupt the active turn; otherwise we would abort
        // our own pending reply as soon as Mico reopens the mic.
        if (line.contains("[TtsCard]: onWakeup")) {
            return line.contains("isVoiceWakeup=true");
        }
        return line.contains("onWakeupWithoutSound")
                || isWakeViewLine(line)
                || line.contains("localWakeupHandle");
    }

    /** Mico received SpeechRecognizer.ExpectSpeech from our arm query; UiHandler mReOpenMic=true. */
    public static boolean isExpectSpeechLine(String line) {
        if (line == null) return false;
        return line.contains("msg.what=4002")
                || (line.contains("ExpectSpeech") && line.contains("SpeechRecognizer"));
    }

    /** Native WakeupView/ASR listening window is gone (silent timeout or cancelled). */
    public static boolean isFollowupDismissLine(String line) {
        if (line == null) return false;
        // "handleDone.status=2/3" is logged even while isDialogContinuous() keeps the window
        // open; treating it as dismiss caused premature session teardown / UI reload loops.
        return isOverlayDismissLine(line)
                || line.contains("[TtsCard]: onWakeupCancel");
    }

    /** WakeupView dialog actually closed; used to avoid running an AI turn with no visible UI. */
    public static boolean isOverlayDismissLine(String line) {
        return line != null && line.contains("[WakeupView]:dismiss");
    }

    /**
     * Native WakeupView becomes active/shows content. In addition to show() (fresh dialog), the
     * reused-dialog flow emits onStart/clearText/autoDismiss without a fresh show() log, so those
     * lines must also trigger pre-emption while our overlay is listening or busy.
     */
    public static boolean isWakeViewLine(String line) {
        if (line == null) return false;
        // MICO logs "setTextContent: ----- has dismissed" after WakeupView is already gone.
        // Treating those as a fresh WakeupView show caused a storm of overlay re-attaches and
        // destabilised Mico's dialog window (leaked focusable WakeupView on top of other apps).
        if (line.contains("has dismissed")) return false;
        return line.contains("[WakeupView]:show")
                || line.contains("[WakeupView]:onStart")
                || line.contains("[WakeupView]:setTextContent")
                || line.contains("[WakeupView]:showNlp")
                || line.contains("[WakeupView]:waitNlp");
    }

    private static String clean(String t) {
        return t.replaceAll("[\\r\\n]+", " ").trim();
    }
}
