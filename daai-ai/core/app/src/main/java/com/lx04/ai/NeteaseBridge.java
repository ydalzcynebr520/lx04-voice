package com.lx04.ai;

import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.os.SystemClock;
import android.view.KeyEvent;

/**
 * 大爱 AI 网易云音乐手表版（com.netease.cloudmusic.iot）统一桥接：
 * - 默认播放「我喜欢的音乐」：冷启动手表版主页后点击收藏卡片播放三角（800×480 固定布局），
 *   这是当前手表版最稳定、不依赖搜索的播放入口；
 * - 指定歌名：通过网易云 BYD 车机语音广播搜索（冷启动后热进程下实测可用），失败自动回退收藏列表；
 * - 播放控制：标准 MediaSession 媒体键（上一首/播放/暂停/下一首）；
 * - 当前播放状态：解析 dumpsys media_session。
 * 所有调用都可能在后台线程执行（会 sleep 3~8 秒）；操作 UI 的调用方自行 post 回主线程。
 */
public final class NeteaseBridge {
    private static final String TAG = "LX04Netease";
    public static final String PKG = "com.netease.cloudmusic.iot";
    public static final String LAUNCHER = "com.netease.cloudmusic.audio.loading.IotLauncherActivity";
    public static final String PLAYER = "com.netease.cloudmusic.audio.player.IotPlayerActivity";
    public static final String RX = "com.netease.cloudmusic.iot.byd.broadcast.BydControlBroadcastReceiver";
    private static final String ACT_SEARCH = "com.byd.action.AUTOVOICE_SEARCH";
    private static final String FAVORITE_NAME = "我喜欢的音乐";
    // IotLauncherActivity 主页「我喜欢的音乐」卡片下方「查看详情」按钮（实机 800×480 固定坐标）：
    // 该入口会打开 IotPlayerActivity 并自动播放；旧坐标 (488,190) 播放三角在当前版本点按无响应。
    private static final int FAV_TAP_X = 488;
    private static final int FAV_TAP_Y = 302;
    // IotPlayerActivity 左下角播放/暂停按钮（兜底：已进入播放页但处于暂停时点它）。
    private static final int PLAYER_PLAY_X = 80;
    private static final int PLAYER_PLAY_Y = 428;

    private NeteaseBridge() {}

    public static class Now {
        public boolean running;
        public boolean playing;
        public boolean paused;
        public String title = "";
        public String artist = "";
        public String desc = "";
        public String stateText() {
            if (!running) return "网易云音乐未在运行";
            if (!playing && !paused) return "暂时无法确认网易云音乐的播放状态";
            if (desc.isEmpty()) return playing ? "正在播放" : "已暂停";
            return (playing ? "正在播放：" : "已暂停：") + desc;
        }
    }

    public static boolean isInstalled(Context c) {
        if (c == null) return false;
        try {
            c.getPackageManager().getPackageInfo(PKG, 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean isRunning() {
        String[] r = RootBridge.execSync("pidof " + PKG, 1200);
        return "0".equals(r[0]) && r[1] != null && !r[1].trim().isEmpty();
    }

    private static String shq(String s) {
        if (s == null) return "''";
        return "'" + s.replace("'", "'\\''") + "'";
    }

    /** Opens the NetEase watch launcher (returns a speakable result). */
    public static String openApp(Context c) {
        if (!isInstalled(c)) throw new AiTools.Failure("设备未安装网易云音乐手表版");
        SafeAudio.capStream(c, android.media.AudioManager.STREAM_MUSIC);
        String[] launch = RootBridge.execSync("am start -n " + PKG + "/" + LAUNCHER, 12000);
        if (!RootBridge.launched(launch)) throw new AiTools.Failure("网易云音乐启动失败，请检查应用是否可用");
        return "已打开网易云音乐";
    }

    /** Fire-and-forget open using app context (safe from UI thread). */
    public static void openAppAsync(Context c) {
        try {
            Intent i = new Intent();
            i.setClassName(PKG, LAUNCHER);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            c.startActivity(i);
        } catch (Throwable t) {
            RootBridge.exec("am start -n " + PKG + "/" + LAUNCHER, null);
        }
    }

    private static String cleanQuery(String raw) {
        if (raw == null) return "";
        String q = raw.trim();
        q = q.replaceAll("^(小爱同学|小爱|大爱|请|帮我|麻烦|给我|再|我要)+", "").trim();
        q = q.replaceAll("^(播放一下|播放|放一下|放|听一下|听|来一首|来首|点一首|点首|点歌|搜索播放|搜索并播放|搜索|我想听|想听)", "").trim();
        q = q.replaceAll("[。.!！?？\\s]+$", "").trim();
        if (q.matches("^(随便)?(放点|来点|播放点|听听)?音乐$") || q.matches("^(放首歌|来首歌|听歌|放歌|播放歌曲|播放歌|来点歌|随机播放)$")) {
            return FAVORITE_NAME;
        }
        // "我喜欢的音乐 / 我的收藏" is a NetEase special playlist-style keyword; never split it as 歌手+歌名.
        if (q.matches("^(我|你)?(最)?喜欢的(音乐|歌|歌曲|歌单)$") || q.matches("^(我的)?收藏(的)?(音乐|歌|歌曲|歌单)?$")) {
            return FAVORITE_NAME;
        }
        q = q.replaceAll("(吧|呗|啊|呀|嘛|哈|好吗|好不好)+$", "").trim();
        q = q.replaceAll("^(一首|首|歌曲|音乐|歌)\\s*[：:，,]?\\s*", "").trim();
        q = q.replaceAll("的歌$", "").trim();
        if (q.length() > 40) q = q.substring(0, 40);
        return q;
    }

    private static void coldStartLauncher() {
        RootBridge.execSync("am force-stop " + PKG, 4000);
        sleep(350);
        RootBridge.execSync("am start -n " + PKG + "/" + LAUNCHER, 12000);
        sleep(2900);
    }

    private static Now waitPlaying(long timeoutMs) {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        Now last = new Now();
        while (SystemClock.elapsedRealtime() < deadline) {
            sleep(350);
            last = nowPlaying();
            if (last.playing && last.title != null && !last.title.isEmpty()) return last;
        }
        return last;
    }

    /**
     * 默认播放「我喜欢的音乐」：强制停止后冷启动手表版主页，等待卡片加载，点击收藏卡片播放三角，
     * 并用 MediaSession 验证真的进入播放；若首次点击未生效（页面加载慢）再补点一次。
     */
    public static String playFavorite(Context c) {
        if (!isInstalled(c)) throw new AiTools.Failure("设备未安装网易云音乐手表版");
        SafeAudio.capStream(c, android.media.AudioManager.STREAM_MUSIC);
        BridgeService.suppressThinkingOverlay(45000L);
        String[] pid = RootBridge.execSync("pidof " + PKG, 3000);
        boolean warm = "0".equals(pid[0]) && !pid[1].trim().isEmpty();
        DiagLog.i(TAG, "playFavorite: bring launcher warm=" + warm);
        RootBridge.execSync("input keyevent KEYCODE_WAKEUP", 3000);
        if (!RootBridge.launched(RootBridge.execSync("am start -n " + PKG + "/" + LAUNCHER, 12000)))
            throw new AiTools.Failure("网易云音乐启动失败，未能播放");
        // 冷启动（force-stop 后/进程被杀）时手表版主页要 10~14 秒才把卡片加载成可点击状态，过早点击无效。
        sleep(warm ? 2600 : 14500);
        for (int attempt = 0; attempt < 3; attempt++) {
            String focus = currentFocus();
            DiagLog.i(TAG, "playFavorite focus=" + shortFocus(focus));
            if (!focus.contains(PKG + "/")) break;
            if (focus.contains("PlayListActivity")) {
                if (!RootBridge.tapIfFocused(PKG, "PlayListActivity", 684, 163)) break;
                sleep(900);
                Now n = waitPlaying(8000);
                if (n.playing) return played("playFavorite playlist", n);
                break;
            }
            if (focus.contains("IotPlayerActivity")) {
                Now n = nowPlaying();
                if (!n.playing && n.paused) {
                    if (!RootBridge.tapIfFocused(PKG, "IotPlayerActivity", PLAYER_PLAY_X, PLAYER_PLAY_Y)) break;
                }
                if (!n.playing) n = waitPlaying(3500);
                if (n.playing) return played("playFavorite player", n);
                break;
            }
            String home = focus.contains("MainActivity") ? "MainActivity" : "IotLauncherActivity";
            if (attempt >= 2 || !focus.contains(home)) break;
            if (attempt > 0) sleep(1800);
            if (!RootBridge.tapIfFocused(PKG, home, FAV_TAP_X, FAV_TAP_Y)) break;
            sleep(900);
            Now n = waitPlaying(3000);
            if (n.playing) return played("playFavorite detail", n);
        }
        throw new AiTools.Failure("未能确认网易云音乐开始播放，请检查前台页面和登录状态");
    }

    private static String played(String stage, Now n) {
        DiagLog.i(TAG, stage + " ok");
        return "已播放「" + FAVORITE_NAME + "」" + (n.desc.isEmpty() ? "" : "，正在播放：" + n.desc);
    }

    private static String currentFocus() {
        String[] fr = RootBridge.execSync("dumpsys window windows 2>/dev/null | grep mCurrentFocus", 5000);
        return "0".equals(fr[0]) ? fr[1] : "";
    }

    private static String shortFocus(String f) {
        if (f == null) return "";
        int i = f.indexOf(PKG);
        return i >= 0 ? f.substring(i) : f.trim();
    }

    /**
     * 播放音乐入口：默认/收藏类关键词直接播放「我喜欢的音乐」；具体歌名走 BYD 搜索（冷启动后热进程），
     * 搜索未命中时自动回退播放「我喜欢的音乐」。
     */
    public static String searchAndPlay(Context c, String rawQuery) {
        if (!isInstalled(c)) throw new AiTools.Failure("设备未安装网易云音乐手表版");
        SafeAudio.capStream(c, android.media.AudioManager.STREAM_MUSIC);
        BridgeService.suppressThinkingOverlay(60000L);
        String q = cleanQuery(rawQuery);
        if (q.isEmpty() || FAVORITE_NAME.equals(q)) return playFavorite(c);
        // 网易云音乐手表版（LX04）没有可用的歌曲搜索能力：历史实测 BYD 搜索广播始终无结果，
        // 直接播放「我喜欢的音乐」，避免先冷启动搜索再回退白等 30 秒。
        DiagLog.i(TAG, "searchAndPlay -> watch build has no search, play favorite playlist");
        String fav = playFavorite(c);
        if (fav != null && fav.startsWith("已播放")) return "网易云音乐手表版暂不支持搜索《" + q + "》，" + fav;
        return fav;
        /* legacy search flow kept below for reference (unreachable)
        String splitKeyword = "", splitArtist = "";
        boolean noArtistSplit = q.matches(".*(喜欢|爱听|常听|收藏)的(音乐|歌|歌曲|歌单)$");
        if (!noArtistSplit) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(.+?)的(.+)$").matcher(q);
            if (m.matches()) {
                String left = m.group(1).trim(), right = m.group(2).trim();
                if (!left.isEmpty() && !right.isEmpty() && left.length() <= 12
                        && !"音乐".equals(right) && !"歌".equals(right) && !"歌曲".equals(right) && !"歌单".equals(right)) {
                    splitArtist = left;
                    splitKeyword = right;
                }
            } else {
                String[] parts = q.split("\\s+");
                if (parts.length == 2 && parts[0].length() <= 10 && parts[1].length() > 0) {
                    splitArtist = parts[0].trim();
                    splitKeyword = parts[1].trim();
                }
            }
        }
        DiagLog.i(TAG, "searchAndPlay q=" + q + " splitArtist=" + splitArtist + " splitKeyword=" + splitKeyword);
        // 冷启动是 BYD 搜索广播稳定生效的前提（实机：force-stop -> launcher -> 约 3s -> broadcast）。
        coldStartLauncher();
        boolean sent = sendSearch(q, "");
        if (!sent) {
            DiagLog.w(TAG, "search broadcast send failed -> fallback favorite");
            String fb = playFavorite(c);
            return "搜索指令发送失败，" + fb;
        }
        Now full = waitResult(q, null, 4200);
        boolean fullMatch = full.playing && matchesTitle(normTitle(full.title), normTitle(q));
        DiagLog.i(TAG, "searchAndPlay full q=" + q + " result=" + full.desc + " playing=" + full.playing + " match=" + fullMatch);
        if (fullMatch) return "已让网易云音乐搜索并播放《" + q + "》";
        if (!splitKeyword.isEmpty()) {
            boolean s2 = sendSearch(splitKeyword, splitArtist);
            if (s2) {
                Now split = waitResult(splitKeyword, full.title, 3500);
                boolean splitMatch = split.playing && matchesTitle(normTitle(split.title), normTitle(splitKeyword));
                DiagLog.i(TAG, "searchAndPlay split kw=" + splitKeyword + " artist=" + splitArtist
                        + " result=" + split.desc + " playing=" + split.playing + " match=" + splitMatch);
                if (splitMatch) return "已让网易云音乐搜索并播放：" + splitArtist + "《" + splitKeyword + "》";
            }
        }
        DiagLog.w(TAG, "searchAndPlay no match for q=" + q + " -> fallback favorite playlist");
        String fb = playFavorite(c);
        return "没搜到《" + q + "》，" + fb;
        */
    }

    /**
     * Polls MediaSession after a search: returns on matching title; if oldTitle == null stops on
     * any song title change; otherwise waits for a changed title or matching title until timeout.
     */
    private static Now waitResult(String query, String oldTitle, long timeoutMs) {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        String oldNorm = oldTitle == null ? "" : normTitle(oldTitle);
        String qNorm = normTitle(query);
        Now last = new Now();
        while (SystemClock.elapsedRealtime() < deadline) {
            sleep(350);
            last = nowPlaying();
            String t = normTitle(last.title);
            if (t.isEmpty()) continue;
            if (matchesTitle(t, qNorm)) return last;
            if (oldTitle == null) return last;
            if (!oldNorm.isEmpty() && !t.equals(oldNorm)) return last;
        }
        return last;
    }

    /** True when the MediaSession title looks like the requested keyword (tolerates "(Live)" etc.). */
    private static boolean matchesTitle(String titleNorm, String queryNorm) {
        if (titleNorm.isEmpty() || queryNorm.isEmpty()) return false;
        if (titleNorm.equals(queryNorm)) return true;
        if (!queryNorm.contains(titleNorm)) return false;
        // Only accept a partial title when it covers most of the query, so "晴天" doesn't
        // accidentally satisfy "周杰伦的晴天" before the artist fallback runs.
        return titleNorm.length() >= Math.min(4, queryNorm.length());
    }

    private static String normTitle(String s) {
        if (s == null) return "";
        String x = s.toLowerCase(java.util.Locale.ROOT);
        x = x.replaceAll("[(（\\[【].*?[)）\\]】]", "");
        x = x.replaceAll("[\\s·•\\-_/\\\\.,，。!！?？、'\"“”‘’《》<>()（）\\[\\]【】]", "");
        return x;
    }

    private static boolean sendSearch(String keyword, String artist) {
        StringBuilder sb = new StringBuilder();
        sb.append("am broadcast --include-stopped-packages -a ").append(ACT_SEARCH)
                .append(" -n ").append(PKG).append("/").append(RX)
                .append(" --es pkgName ").append(PKG)
                .append(" --es EXTRA_KEYWORDS_SEARCH ").append(shq(keyword))
                .append(" --ez IS_BACKGROUND true");
        if (artist != null && !artist.isEmpty()) {
            sb.append(" --es EXTRA_ARTIST_SEARCH ").append(shq(artist));
        }
        String[] r = RootBridge.execSync(sb.toString(), 8000);
        DiagLog.i(TAG, "search broadcast rc=" + r[0]);
        return "0".equals(r[0]);
    }

    /** Play / pause / toggle / next / prev / stop / status. */
    public static String control(Context c, String action) {
        if (!isInstalled(c)) throw new AiTools.Failure("设备未安装网易云音乐手表版");
        String a = action == null ? "" : action.trim().toLowerCase(java.util.Locale.ROOT);
        if ("status".equals(a)) return statusText();
        if ("open".equals(a)) return openApp(c);
        if (!"pause".equals(a) && !"stop".equals(a)) SafeAudio.capStream(c, android.media.AudioManager.STREAM_MUSIC);
        boolean wantsPlay = "play".equals(a) || "toggle".equals(a);
        if (!isRunning()) {
            // 进程未运行时的「播放/继续播放/切换」默认进入收藏列表，避免只拉起主页或播放上次缓存列表。
            if (wantsPlay) return playFavorite(c);
            if ("next".equals(a) || "prev".equals(a) || "previous".equals(a)) {
                if (!RootBridge.launched(RootBridge.execSync("am start -n " + PKG + "/" + LAUNCHER, 12000)))
                    throw new AiTools.Failure("网易云音乐启动失败");
                sleep(1800);
            } else {
                throw new AiTools.Failure("网易云音乐未在运行");
            }
        }
        int code;
        String label;
        switch (a) {
            case "play": code = KeyEvent.KEYCODE_MEDIA_PLAY; label = "播放"; break;
            case "pause": code = KeyEvent.KEYCODE_MEDIA_PAUSE; label = "暂停"; break;
            case "next": code = KeyEvent.KEYCODE_MEDIA_NEXT; label = "下一首"; break;
            case "prev":
            case "previous": code = KeyEvent.KEYCODE_MEDIA_PREVIOUS; label = "上一首"; break;
            case "stop": code = KeyEvent.KEYCODE_MEDIA_PAUSE; label = "停止"; break;
            default: code = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE; label = "播放/暂停切换"; break;
        }
        if (Thread.currentThread().isInterrupted()) throw new AiTools.Failure("操作已取消");
        if (!dispatchKey(c, code)) throw new AiTools.Failure("发送网易云音乐控制失败");
        sleep(350);
        Now n = nowPlaying();
        if (("play".equals(a) && n.playing) || (("pause".equals(a) || "stop".equals(a)) && n.paused))
            return n.stateText();
        return "已发送网易云音乐控制：" + label + "，" + n.stateText();
    }

    private static boolean dispatchKey(Context c, int code) {
        try {
            AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                long now = SystemClock.uptimeMillis();
                am.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0));
                am.dispatchMediaKeyEvent(new KeyEvent(now, now + 8, KeyEvent.ACTION_UP, code, 0));
                return true;
            }
        } catch (Throwable ignored) {}
        return "0".equals(RootBridge.execSync("input keyevent " + code, 2500)[0]);
    }

    public static String statusText() {
        Now n = nowPlaying();
        return n.stateText();
    }

    /** Reads the NetEase MediaSession state via root dumpsys (works even though NetEase is a system app). */
    public static Now nowPlaying() {
        Now n = new Now();
        String[] r = RootBridge.execSync("dumpsys media_session", 3000);
        if (!"0".equals(r[0]) || r[1] == null || r[1].isEmpty()) return n;
        n.running = isRunning();
        String[] lines = r[1].split("\n");
        int idx = -1;
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].contains("package=" + PKG)) { idx = i; break; }
        }
        if (idx < 0) return n;
        for (int i = idx; i < lines.length && i < idx + 80; i++) {
            String l = lines[i].trim();
            if (i > idx && l.contains("package=") && !l.contains("package=" + PKG)) break;
            if (l.contains("state=PlaybackState")) {
                int p = l.indexOf("{state=");
                if (p >= 0) {
                    int q = p + 7;
                    int e = q;
                    while (e < l.length() && Character.isDigit(l.charAt(e))) e++;
                    try {
                        int st = Integer.parseInt(l.substring(q, e));
                        n.playing = (st == 3);
                    n.paused = (st == 2 || st == 1);
                    } catch (Throwable ignored) {}
                }
            }
            int d = l.indexOf("description=");
            if (d >= 0) {
                // Example: metadata: size=..., description=晴天, Jay, 晴天, ...
                String raw = l.substring(d + 12).trim();
                String[] parts = raw.split(",");
                String title = parts.length > 0 ? parts[0].trim() : "";
                String artist = parts.length > 1 ? parts[1].trim() : "";
                if (!title.isEmpty() && !"null".equals(title)) n.title = title;
                if (!artist.isEmpty() && !"null".equals(artist)) n.artist = artist;
            }
        }
        if (!n.title.isEmpty()) {
            n.desc = n.artist.isEmpty() ? n.title : (n.title + " - " + n.artist);
        }
        return n;
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new java.util.concurrent.CancellationException();
        }
    }
}
