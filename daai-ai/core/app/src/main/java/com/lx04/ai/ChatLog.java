package com.lx04.ai;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Rolling conversation memory. Only adjacent, complete pairs can enter the next prompt. */
public final class ChatLog {
    private static final String PREF = "daai_ai_hist";
    private static final String KEY = "history";
    private static final int MAX_TURNS = 6;
    static final int MAX_TEXT = 8000;
    public static final int MAX_BYTES = 64 * 1024;
    private static final java.util.concurrent.atomic.AtomicLong generation = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.ExecutorService WRITER =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "daai-history");
                thread.setDaemon(true);
                return thread;
            });
    private static volatile boolean clearFailed;

    static long generation() { return generation.get(); }

    public static class Msg {
        public final String role;
        public final String text;
        public Msg(String role, String text) { this.role = role; this.text = text; }
    }

    static final class History {
        final List<Msg> messages = new ArrayList<>(MAX_TURNS * 2);
        String json = "[]";
        int bytes;
    }

    /** The status provider polls every second. Keep just the two counters between reads. */
    static final class Stats {
        final int turns, bytes;

        Stats(History history) {
            turns = history.messages.size() / 2;
            bytes = history.bytes;
        }
    }

    private ChatLog() {}

    private static SharedPreferences preferences(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    private static boolean valid(Msg msg, String role) {
        return msg != null && role.equals(msg.role) && msg.text != null && !msg.text.trim().isEmpty();
    }

    // Encode the fixed schema once per pair. Charge the actual escaped UTF-8 bytes, including
    // separators and brackets. The host checks use the same encoder without Android's JSON stubs.
    private static String encode(Msg msg) {
        StringBuilder out = new StringBuilder();
        out.append("{\"role\":\"").append(msg.role).append("\",\"text\":\"");
        for (int i = 0; i < msg.text.length(); i++) {
            char c = msg.text.charAt(i);
            switch (c) {
                case '"': case '\\': out.append('\\').append(c); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        out.append("\\u00").append(Character.forDigit(c >> 4, 16)).append(Character.forDigit(c & 15, 16));
                    } else if (Character.isHighSurrogate(c) && i + 1 < msg.text.length()
                            && Character.isLowSurrogate(msg.text.charAt(i + 1))) {
                        out.append(c).append(msg.text.charAt(++i));
                    } else {
                        out.append(Character.isSurrogate(c) ? '\ufffd' : c);
                    }
            }
        }
        return out.append("\"}").toString();
    }

    static History fit(List<Msg> source) {
        History result = new History();
        if (source == null) return result;
        List<String> pairs = new ArrayList<>(MAX_TURNS);
        int bytes = 2;
        for (int i = source.size() - 1; i > 0 && pairs.size() < MAX_TURNS; i--) {
            Msg user = source.get(i - 1);
            Msg reply = source.get(i);
            if (!valid(user, "user") || !valid(reply, "assistant")) continue;
            i--;
            user = new Msg("user", SpokenText.prefix(user.text, MAX_TEXT));
            reply = new Msg("assistant", SpokenText.prefix(reply.text, MAX_TEXT));
            if (!valid(user, "user") || !valid(reply, "assistant")) continue;
            String pair = encode(user) + "," + encode(reply);
            bytes += pair.getBytes(StandardCharsets.UTF_8).length + (pairs.isEmpty() ? 0 : 1);
            if (bytes > MAX_BYTES) break;
            pairs.add(0, pair);
            result.messages.add(0, reply);
            result.messages.add(0, user);
            result.bytes = bytes;
        }
        result.json = "[" + String.join(",", pairs) + "]";
        return result;
    }

    static History decode(String raw) {
        // Allow migration of moderately oversized 1.9.x histories, bound the parser's input.
        if (raw == null || raw.isEmpty() || raw.length() > MAX_BYTES * 4) return new History();
        try {
            JSONTokener reader = new JSONTokener(raw);
            JSONArray array = new JSONArray(reader);
            if (reader.nextClean() != 0) return new History();
            List<Msg> source = new ArrayList<>(array.length());
            for (int i = 0; i < array.length(); i++) {
                JSONObject obj = array.optJSONObject(i);
                Object role = obj == null ? null : obj.opt("role");
                Object text = obj == null ? null : obj.opt("text");
                // Keep a gap: a damaged element must not join two unrelated turns.
                source.add(role instanceof String && text instanceof String ? new Msg((String) role, (String) text) : null);
            }
            return fit(source);
        } catch (Exception | StackOverflowError invalid) {
            return new History();
        }
    }

    private static History history(Context c, String scope) {
        if (c == null || clearFailed || !scope.equals(Cfg.scope(c))) return new History();
        SharedPreferences sp = preferences(c);
        try {
            if (!scope.equals(sp.getString("scope", "")) || sp.getBoolean("clearing", false))
                return new History();
            return decode(sp.getString(KEY, null));
        } catch (ClassCastException invalid) {
            return new History();
        }
    }

    static Stats stats(Context c) {
        return new Stats(c == null ? new History() : history(c, Cfg.scope(c)));
    }

    public static int historyTurns(Context c) { return stats(c).turns; }
    public static int historyBytes(Context c) { return stats(c).bytes; }

    static java.util.concurrent.Future<Boolean> clearAsync(Context c, java.util.function.Consumer<Boolean> callback) {
        generation.incrementAndGet();
        clearFailed = true;
        return WRITER.submit(() -> {
            boolean ok = false;
            try {
                if (c != null) {
                    SharedPreferences sp = preferences(c);
                    // A durable tombstone also covers a process exit before deletion finishes.
                    boolean marked = sp.edit().putBoolean("clearing", true).commit();
                    ok = sp.edit().remove(KEY).remove("scope").remove("clearing").commit();
                    if (!ok && marked) sp.edit().putBoolean("clearing", true).commit();
                }
            } catch (RuntimeException ignored) {
                ok = false;
            }
            clearFailed = !ok;
            if (callback != null) callback.accept(ok);
            return ok;
        });
    }

    public static boolean clear(Context c) {
        try { return clearAsync(c, null).get(); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        catch (Exception e) { return false; }
    }

    static List<Msg> historyFor(Context c, String scope, String user) {
        List<Msg> list = new ArrayList<>();
        try { list = WRITER.submit(() -> history(c, scope).messages).get(); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        catch (Exception ignored) {}
        list.add(new Msg("user", SpokenText.prefix(user, MAX_TEXT)));
        return list;
    }

    static void enqueue(Context c, String scope, TurnCommit.Pair pair, java.util.function.Consumer<Boolean> done) {
        WRITER.execute(() -> {
            boolean saved;
            try {
                saved = commitTurn(c, scope, pair.generation, pair.user, pair.reply);
            } catch (RuntimeException e) { saved = false; }
            done.accept(saved);
        });
    }

    static boolean commitTurn(Context c, long startedIn, String user, String reply) {
        return c != null && commitTurn(c, Cfg.scope(c), startedIn, user, reply);
    }

    private static boolean commitTurn(Context c, String scope, long startedIn, String user, String reply) {
        if (!scope.equals(Cfg.scope(c)) || startedIn != generation() || clearFailed || user == null || reply == null) return false;
        Msg question = new Msg("user", SpokenText.prefix(user, MAX_TEXT));
        Msg answer = new Msg("assistant", SpokenText.prefix(reply, MAX_TEXT));
        if (!valid(question, "user") || !valid(answer, "assistant")) return false;
        List<Msg> list = history(c, scope).messages;
        list.add(question);
        list.add(answer);
        History fitted = fit(list);
        if (fitted.messages.isEmpty() || startedIn != generation()) return false;
        SharedPreferences sp = preferences(c);
        return Cfg.commit(sp, sp.edit().putString(KEY, fitted.json).putString("scope", scope))
                && startedIn == generation() && scope.equals(Cfg.scope(c));
    }
}
