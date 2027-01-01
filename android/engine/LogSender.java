package top.niunaijun.blackbox.utils;

import java.io.File;

/** Replaces upstream's uploader: nothing leaves the phone. */
public class LogSender {
    public static String send(String chatId, File logFile, String caption) {
        return "disabled";
    }
}
