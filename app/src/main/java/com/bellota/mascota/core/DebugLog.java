package com.bellota.mascota.core;

import android.content.Context;
import android.util.Log;
import com.bellota.mascota.BuildConfig;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/** Registro local persistente de diagnóstico. No guardar audio, transcripciones ni secretos. */
public final class DebugLog {
    private static final boolean TEMPORARY_DIAGNOSTICS_ENABLED = true;
    private static final int MAX_LINES = 700;
    private static final int MAX_LINE_LENGTH = 900;
    private static final String PREFS = "bellota_diagnostic_log";
    private static final String KEY_LINES = "events";
    private static final ArrayDeque<String> LINES = new ArrayDeque<>();
    private static final SimpleDateFormat TIME = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);
    private static final AtomicLong SEQUENCE = new AtomicLong(0);
    private static Context appContext;
    private static boolean loaded;

    private DebugLog() { }

    public static synchronized void initialize(Context context) {
        if (context == null) return;
        appContext = context.getApplicationContext();
        if (loaded) return;
        String saved = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LINES, "");
        if (saved != null && !saved.isEmpty()) {
            String[] entries = saved.split("\\n");
            int start = Math.max(0, entries.length - MAX_LINES);
            for (int i = start; i < entries.length; i++) if (!entries[i].isEmpty()) LINES.addLast(entries[i]);
            SEQUENCE.set(LINES.size());
        }
        loaded = true;
        add("OK", "Diagnostic", "Registro persistente inicializado; eventos recuperados=" + LINES.size(), null);
    }

    private static boolean enabled() { return BuildConfig.DEBUG || TEMPORARY_DIAGNOSTICS_ENABLED; }
    public static void i(String tag, String message) { if (!enabled()) return; add("OK", tag, message, null); if (BuildConfig.DEBUG) Log.i(tag, message); }
    public static void w(String tag, String message) { if (!enabled()) return; add("WARN", tag, message, null); if (BuildConfig.DEBUG) Log.w(tag, message); }
    public static void w(String tag, String message, Throwable t) { if (!enabled()) return; add("WARN", tag, message, t); if (BuildConfig.DEBUG) Log.w(tag, message, t); }
    public static void e(String tag, String message) { if (!enabled()) return; add("ERROR", tag, message, null); if (BuildConfig.DEBUG) Log.e(tag, message); }
    public static void e(String tag, String message, Throwable t) { if (!enabled()) return; add("ERROR", tag, message, t); if (BuildConfig.DEBUG) Log.e(tag, message, t); }

    public static void stage(String component, String step, boolean success, String detail, long durationMs) {
        StringBuilder message = new StringBuilder();
        message.append(success ? "COMPLETADO" : "FALLÓ").append(" | ").append(step);
        if (durationMs >= 0) message.append(" | duración=").append(durationMs).append("ms");
        if (detail != null && !detail.trim().isEmpty()) message.append(" | ").append(detail);
        if (success) i(component, message.toString()); else e(component, message.toString());
    }

    private static synchronized void add(String level, String tag, String message, Throwable t) {
        String shortTag = tag == null ? "General" : tag.replace("Bellota", "");
        StringBuilder line = new StringBuilder();
        line.append(String.format(Locale.US, "#%06d ", SEQUENCE.incrementAndGet()))
            .append(TIME.format(new Date())).append(' ').append(level).append(' ')
            .append(shortTag).append(" [").append(Thread.currentThread().getName()).append("]: ")
            .append(sanitize(message));
        if (t != null) {
            line.append(" [excepción=").append(t.getClass().getSimpleName());
            Throwable cause = t;
            int depth = 0;
            while (cause != null && depth < 3) {
                String detail = cause.getMessage();
                if (detail != null && !detail.trim().isEmpty()) {
                    line.append(depth == 0 ? ": " : " | causa: ").append(sanitize(detail));
                }
                cause = cause.getCause();
                depth++;
            }
            line.append(']');
        }
        String value = line.toString();
        if (value.length() > MAX_LINE_LENGTH) value = value.substring(0, MAX_LINE_LENGTH) + "…";
        LINES.addLast(value);
        while (LINES.size() > MAX_LINES) LINES.removeFirst();
        persist();
    }

    public static String sanitizeForReport(String value) {
        return sanitize(value);
    }

    private static String sanitize(String value) {
        if (value == null) return "";
        String safe = value.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ');
        safe = safe.replaceAll("(?i)(AIza[0-9A-Za-z_-]{20,}|sk-[0-9A-Za-z_-]{10,}|Bearer\\s+[^\\s]+)", "[REDACTED]");
        safe = safe.replaceAll("(?i)([\"']?(?:access[_-]?key|api[_-]?key|x-api-key|authorization|refresh[_-]?token|token|password|secret)[\"']?\\s*[=:]\\s*[\"']?)[^\"',;\\s}]+", "$1[REDACTED]");
        return safe;
    }

    private static synchronized void persist() {
        if (appContext == null) return;
        StringBuilder out = new StringBuilder();
        for (String line : LINES) out.append(line).append('\n');
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_LINES, out.toString()).apply();
    }

    public static synchronized String dump() {
        if (!enabled()) return "";
        StringBuilder out = new StringBuilder();
        for (String line : LINES) out.append(line).append('\n');
        return out.toString();
    }
    public static synchronized int size() { return LINES.size(); }
    public static synchronized void clear() {
        LINES.clear();
        SEQUENCE.set(0);
        persist();
        i("BellotaDiagnostic", "Historial borrado por solicitud del usuario.");
    }
}