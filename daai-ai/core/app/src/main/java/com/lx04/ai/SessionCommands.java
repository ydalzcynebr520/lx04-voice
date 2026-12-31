package com.lx04.ai;

/** Only standalone commands may change a session. Keep quotes and other literal symbols. */
enum SessionCommands {
    NONE(""), STOP(""), TOPIC("好，我们换个话题。"), RESTART("好，重新开始。");

    final String confirmation;

    SessionCommands(String confirmation) {
        this.confirmation = confirmation;
    }

    static SessionCommands match(String text, boolean followupActive, boolean busy, boolean nativeSpeaking) {
        String phrase = NativeRules.stripLeadingWake(text).replaceAll("[\\s　，。！？、,.!?~～；;…]", "");
        switch (phrase) {
            case "停止播报":
            case "停止回答":
            case "别说了":
            case "不用说了":
            case "不要再说了":
            case "退出对话":
            case "结束对话":
            case "不聊了":
            case "停止":
            case "退出":
            case "退下":
            case "停止对话":
                return STOP;
        }
        if (!followupActive || busy || nativeSpeaking) return NONE;
        switch (phrase) {
            case "换个话题":
            case "换一个话题":
            case "换个新话题":
                return TOPIC;
            case "重新开始":
            case "重新开始对话":
                return RESTART;
            default:
                return NONE;
        }
    }
}
