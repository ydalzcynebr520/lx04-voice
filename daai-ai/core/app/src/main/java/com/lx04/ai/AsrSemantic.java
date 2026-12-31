package com.lx04.ai;

import java.util.Locale;

/**
 * 语音识别语义归一化（v1.3.0）：
 * LX04 原厂 ASR / Vosk 离线 ASR 经常丢掉动词（「开启连续对话」→「连续对话功能」）、
 * 在英文/中文之间插入空格（「打开 mt 管理器」）或把常用词识别成同音字。
 * 这里只做保守的命令级纠正，供本地快路径理解；不改变普通问答的原始文本。
 */
public final class AsrSemantic {
    private AsrSemantic() {}

    private static final String CONT =
            "(?:连续对话|连续对化|多轮对话|持续对话|连续聊天|连续交流)";
    private static final String CONT_SUFFIX =
            "(?:功能|模式|开关|服务|状态)?";

    /** 保守的同音/格式纠正，用于快路径匹配与打开应用目标。 */
    public static String canonical(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        // 常见 ASR 同音字（只纠正句首的「代开/带开」）
        s = s.replaceFirst("^(代开|带开|大凯)", "打开");
        // MT 管理器与英文间的空格变体
        s = s.replaceAll("(?i)(?:m\\s*t|mt)\\s*管理器?", "MT管理器");
        // 网易云音乐常见变体（保留原意）
        s = s.replaceAll("网易云(?=手表)", "网易云音乐");
        return s;
    }

    /** 把连续对话相关说法压缩成规范关键词，用于意图判断。 */
    private static String compactIntent(String raw) {
        String s = NativeRules.stripLeadingWake(raw == null ? "" : raw);
        s = canonical(s);
        s = s.toLowerCase(Locale.ROOT);
        s = s.replaceAll("[\\s，,。.、:：!！?？~·\\-—_]+", "");
        // 去掉常见礼貌/口头前缀
        for (int i = 0; i < 3; i++) {
            String n = s.replaceFirst("^(请问|请|帮我|帮忙|麻烦|那个|嗯嗯|嗯|呃|啊|就是|再|给我|把|将|我想|我要|我想要|我想把|可以帮我|能不能帮我)", "");
            if (n.equals(s)) break;
            s = n;
        }
        s = s.replaceAll("(吧|呗|啊|呀|嘛|哈|好吗|好不好|谢谢|一下)+$", "");
        return s;
    }

    private static boolean questionLike(String raw) {
        if (raw == null) return false;
        return raw.contains("?") || raw.contains("？") || raw.contains("请问") || raw.contains("怎么") || raw.contains("如何") || raw.contains("为什么")
                || raw.contains("能不能") || raw.contains("可以吗") || raw.contains("是什么")
                || raw.contains("哪个") || raw.contains("啥") || raw.contains("原理")
                || raw.contains("区别") || raw.contains("怎么弄");
    }

    /** 是否明确要求退出连续对话（或“不要连续对话”）。 */
    public static boolean wantsContinuousOff(String raw) {
        if (questionLike(raw)) return false;
        String s = compactIntent(raw);
        if (s.isEmpty()) return false;
        String off = "(?:关闭|关掉|退出|结束|停止|取消|禁用|停用)";
        return s.matches("(?:" + off + "|不要|不用|别用|别开)(?:一下)?" + CONT + CONT_SUFFIX)
                || s.matches(CONT + CONT_SUFFIX + off);
    }

    public static boolean wantsContinuousOn(String raw) {
        if (questionLike(raw)) return false;
        String s = compactIntent(raw);
        String on = "(?:开启|打开|启动|进入|启用|开始|开)";
        return s.matches("(?:" + on + "(?:一下)?)?" + CONT + CONT_SUFFIX)
                || s.matches(CONT + CONT_SUFFIX + on);
    }
}
