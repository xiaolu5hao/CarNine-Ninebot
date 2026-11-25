package com.github.carnine.diag;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 全局日志本：所有模块往这里写，界面按版本号刷新；支持整段导出为 CarNine.log。
 *
 * <p>刻意不依赖任何 Android API，方便在桌面 JVM 里做单元测试。
 */
public final class LogBook {

    private static final LogBook INSTANCE = new LogBook();
    private static final int MAX_LINES = 4000;

    private final ArrayDeque<String> lines = new ArrayDeque<>();
    private final List<String> header = new ArrayList<>();
    private final SimpleDateFormat time = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
    private long version;

    private LogBook() {
    }

    public static LogBook get() {
        return INSTANCE;
    }

    /** 写入「本机信息」区，只显示在导出内容的最前面。 */
    public synchronized void header(String line) {
        header.add(line);
        version++;
    }

    public synchronized void clearHeader() {
        header.clear();
        version++;
    }

    public synchronized void add(String line) {
        lines.addLast(time.format(new Date()) + "  " + line);
        while (lines.size() > MAX_LINES) {
            lines.removeFirst();
        }
        version++;
    }

    /** 不带时间戳的整行（比如分隔线）。 */
    public synchronized void addRaw(String line) {
        lines.addLast(line);
        while (lines.size() > MAX_LINES) {
            lines.removeFirst();
        }
        version++;
    }

    public synchronized void clear() {
        lines.clear();
        version++;
    }

    public synchronized long version() {
        return version;
    }

    /** 最近 max 行，用于界面显示。 */
    public synchronized List<String> tail(int max) {
        List<String> all = new ArrayList<>(lines);
        int from = Math.max(0, all.size() - max);
        return new ArrayList<>(all.subList(from, all.size()));
    }

    /** 完整日志（含本机信息头），用于复制/导出。 */
    public synchronized String text() {
        StringBuilder sb = new StringBuilder();
        sb.append("==== CarNine 日志 ====\n");
        for (String h : header) {
            sb.append(h).append('\n');
        }
        sb.append("---- 运行日志 ----\n");
        for (String l : lines) {
            sb.append(l).append('\n');
        }
        return sb.toString();
    }
}
