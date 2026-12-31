package com.lx04.ai;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.util.Log;

import org.json.JSONObject;

/**
 * Sends our AI reply into stock MicoLauncher via its exported UBUS/Schema entry:
 *   path=mibrain, method=ai_tts_request, payload={tts_text, show_ui:true}
 * Stock Mico displays its native AI page / WakeupView and speaks with native Xiaomi TTS.
 *
 * v1.6: No Mico APK modification and no third-party desktop/overlay is involved.
 * Continuous follow-up is driven by Mico's own WakeupView + native ASR:
 *   - requestFollowUpMic() sends a harmless native nlp_request whose cloud reply contains
 *     SpeechRecognizer.ExpectSpeech (it only sets Mico's internal mReOpenMic flag because
 *     TTS is disabled by nlp_request's control context).
 *   - When the following ai_tts_request TTS finishes, Mico itself observes mReOpenMic=true,
 *     calls OperationManager.onWakeup(false,false), re-shows WakeupView (which clears old
 *     text) and starts its stock VPM/ASR capture without the wake word.
 *   - In lab ASR-only mode the native request disables NLP/TTS, so our module keeps full
 *     control of the final answer; no native reply can race ours.
 */
public final class XiaomiBridge {
    private static final String TAG = "DaAiAI";
    private static final String ACTION_UBUS = "com.xiaomi.micolauncher.UBUS";
    private static final String PKG = "com.xiaomi.micolauncher";
    private static final String CLS = "com.xiaomi.micolauncher.common.schema.SchemaActivity";
    /** Any safe utterance whose Xiaomi cloud semantic result asks a follow-up -> ExpectSpeech. */
    private static final String FOLLOWUP_ARM_QUERY = "定个闹钟";

    private XiaomiBridge() {}

    public static boolean sendAiTts(Context ctx, String text, boolean showUi) {
        if (PcMic.blocked() || Thread.currentThread().isInterrupted()) return false;
        if (ctx == null) return false;
        String t = SpokenText.fit(text == null ? "" : text.trim(), 2000);
        try {
            JSONObject p = new JSONObject();
            p.put("tts_text", t);
            p.put("show_ui", showUi);
            boolean ok = ubus(ctx, "mibrain", "ai_tts_request", p.toString());
            DiagLog.i(TAG, "native TTS showUi=" + showUi + " sent=" + ok + " len=" + t.length());
            return ok;
        } catch (Throwable e) {
            Log.w(TAG, "sendAiTts", e);
            return false;
        }
    }

    /**
     * Same UBUS ai_tts_request via the local root adb shell. Used by ReminderReceiver, where a
     * background alarm broadcast can be blocked from startActivity; also avoids task switching
     * from our app process.
     */
    enum Handoff { ACCEPTED, REJECTED, UNKNOWN }

    static Handoff sendReminder(Context app, long id, String text, boolean showUi, Runnable dispatch) {
        java.util.function.BooleanSupplier current = () -> !PcMic.blocked()
                && !Thread.currentThread().isInterrupted() && Reminders.claimed(app, id);
        if (!current.getAsBoolean()) return Handoff.REJECTED;
        java.util.concurrent.atomic.AtomicBoolean marked = new java.util.concurrent.atomic.AtomicBoolean();
        Runnable mark = () -> {
            if (dispatch != null && marked.compareAndSet(false, true)) dispatch.run();
        };
        String t = SpokenText.fit(text == null ? "" : text.trim(), 2000);
        try {
            JSONObject p = new JSONObject();
            p.put("tts_text", t);
            p.put("show_ui", showUi);
            String payload = shellQuote(p.toString());
            String cmd = "am start -a " + ACTION_UBUS + " -n " + PKG + "/" + CLS
                    + " --es path mibrain --es method ai_tts_request --es payload " + payload + " 2>&1";
            String[] r = RootBridge.execSync(cmd, 3000L, current, mark);
            if (RootBridge.launched(r)) return Handoff.ACCEPTED;
            if ("124".equals(r[0]) || "126".equals(r[0]) || ("0".equals(r[0]) && r[1].isEmpty()))
                return Handoff.UNKNOWN;
            if (!current.getAsBoolean()) return Handoff.REJECTED;
            mark.run();
            return sendAiTts(app, t, showUi)
                    ? Handoff.ACCEPTED : Handoff.REJECTED;
        } catch (Exception e) {
            return Handoff.UNKNOWN;
        }
    }

    private static String shellQuote(String s) {
        if (s == null) return "''";
        return "'" + s.replace("'", "'\\''") + "'";
    }

    /**
     * Arms Mico's native follow-up listening flag (UiHandler.mReOpenMic) via a native NLP query
     * that returns SpeechRecognizer.ExpectSpeech. No TTS or visible UI is produced: nlp_request
     * disables TTS in its RequestControl context, and the follow-up cloud reply has no Speak.
     * Once armed, finishing the next ai_tts_request makes Mico open WakeupView and native ASR.
     */
    static void requestFollowUpMic(final Context ctx, java.util.function.BooleanSupplier current,
                                   Runnable onDispatched, Runnable onComplete) {
        // Launch from root shell: uid 10046 background-activity starts are sometimes dropped when
        // Mico home/lock screen is foreground, while uid 0 `am start` reliably reaches
        // SchemaActivity -> HomepageSchemaHandler(/nlp_request) -> cloud ExpectSpeech.
        // RootBridge uses wireless adb networking, so it must run on its worker thread.
        final String uri = "mico://home/nlp_request?query=" + Uri.encode(FOLLOWUP_ARM_QUERY);
        java.util.concurrent.atomic.AtomicBoolean marked = new java.util.concurrent.atomic.AtomicBoolean();
        Runnable mark = () -> {
            if (marked.compareAndSet(false, true)) onDispatched.run();
        };
        RootBridge.execIf("am start -a android.intent.action.VIEW -d '" + uri + "' 2>&1", 2000L,
                current, mark, (ok, out) -> {
            if (!current.getAsBoolean()) return;
            if (!RootBridge.launched(ok, out) && !out.contains("超时") && !out.contains("未知")) {
                mark.run();
                fallbackFollowUpMic(ctx, uri);
            }
            onComplete.run();
        });
    }

    private static void fallbackFollowUpMic(Context ctx, String uri) {
        if (ctx == null) return;
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(uri));
            i.setClassName(PKG, CLS);
            // Do NOT use MULTIPLE_TASK: every SchemaActivity start created a separate task,
            // which forced Mico's launcher page/WakeupView through pause/resume and looked like
            // the dialog window "reloading". NEW_TASK + SINGLE_TOP reuses Mico's existing task.
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                    | Intent.FLAG_ACTIVITY_NO_ANIMATION | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                    | Intent.FLAG_ACTIVITY_NO_USER_ACTION);
            ctx.getApplicationContext().startActivity(i);
            DiagLog.i(TAG, "follow-up mic arm requested (fallback startActivity)");
        } catch (Throwable t) {
            Log.w(TAG, "requestFollowUpMic", t);
            DiagLog.w(TAG, "follow-up mic arm request failed: " + t.getClass().getSimpleName());
        }
    }

    public static boolean stopTts(Context ctx) {
        if (ctx == null) return false;
        try {
            JSONObject p = new JSONObject();
            p.put("for_test", true);
            p.put("nlp_text", "");
            p.put("nlp", false);
            p.put("tts", false);
            p.put("nlp_execute", false);
            p.put("uuid", "");
            boolean ok = ubus(ctx, "mibrain", "ai_service", p.toString());
            DiagLog.i(TAG, "stopTts sent=" + ok);
            return ok;
        } catch (Throwable e) {
            Log.w(TAG, "stopTts", e);
            return false;
        }
    }

    /** Explicitly close a lingering Mico listening/answer view only when a session ended. */
    public static boolean stopNativeSpeech(Context ctx) {
        return stopTts(ctx);
    }

    private static boolean ubus(Context ctx, String path, String method, String payload) {
        try {
            Intent i = new Intent(ACTION_UBUS);
            i.setClassName(PKG, CLS);
            i.putExtra("path", path);
            i.putExtra("method", method);
            i.putExtra("payload", payload);
            // CRITICAL: no FLAG_ACTIVITY_MULTIPLE_TASK here. Every UBUS call previously created
            // a new task for the transparent SchemaActivity; when it finished, Mico's activity
            // was resumed/recreated and WakeupView appeared to "load again". Reusing the existing
            // Mico task (NEW_TASK + SINGLE_TOP) keeps the native answer window stable.
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                    | Intent.FLAG_ACTIVITY_NO_ANIMATION | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                    | Intent.FLAG_ACTIVITY_NO_USER_ACTION);
            ctx.getApplicationContext().startActivity(i);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "ubus start failed", t);
            DiagLog.w(TAG, "ubus start failed: " + t.getClass().getSimpleName());
            return false;
        }
    }
}
