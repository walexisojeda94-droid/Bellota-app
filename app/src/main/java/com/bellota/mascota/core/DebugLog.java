package com.bellota.mascota.core;

import android.content.Context;
import android.util.Log;

import com.bellota.mascota.BuildConfig;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/** Registro cronológico local, persistente y exportable de diagnóstico. No guardar transcripciones ni secretos. */
public final class DebugLog {
    private static final boolean TEMPORARY_DIAGNOSTICS_ENABLED = true;
    private static final int MAX_LINES = 1000;
    private static final String PREFS = "bellota_diagnostic_log";
    private static final String KEY_LINES = "events";
    private static final ArrayDeque<String> LINES = new ArrayDeque<>();
    private static final SimpleDateFormat TIME = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);
    private static Context appContext;
    private static boolean loaded;

    private DebugLog() { }

    /** Inicializa persistencia antes de registrar eventos. */
    public static synchronized void initialize(Context context) {
        if (context == null) return;
        appContext = context.getApplicationContext();
        if (loaded) return;
        String saved = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LINES, "");
        if (saved != null && !saved.isEmpty()) {
            String[] entries = saved.split("\\n");
            int start = Math.max(0, entries.length - MAX_LINES);
            for (int i = start; i < entries.length; i++) if (!entries[i].isEmpty()) LINES.addLast(entries[i]);
        }
        loaded = true;
        add("I", "Diagnostic", "Registro persistente inicializado; eventos recuperados=" + LINES.size(), null);
    }

    public static void i(String tag, String message) { if (!BuildConfig.DEBUG && !TEMPORARY_DIAGNOSTICS_ENABLED) return; add("I", tag, message, null); if (BuildConfig.DEBUG) Log.i(tag, message); }
    public static void w(String tag, String message) { if (!BuildConfig.DEBUG && !TEMPORARY_DIAGNOSTICS_ENABLED) return; add("W", tag, message, null); if (BuildConfig.DEBUG) Log.w(tag, message); }
    public static void w(String tag, String message, Throwable t) { if (!BuildConfig.DEBUG && !TEMPORARY_DIAGNOSTICS_ENABLED) return; add("W", tag, message, t); if (BuildConfig.DEBUG) Log.w(tag, message, t); }
    public static void e(String tag, String message) { if (!BuildConfig.DEBUG && !TEMPORARY_DIAGNOSTICS_ENABLED) return; add("E", tag, message, null); if (BuildConfig.DEBUG) Log.e(tag, message); }
    public static void e(String tag, String message, Throwable t) { if (!BuildConfig.DEBUG && !TEMPORARY_DIAGNOSTICS_ENABLED) return; add("E", tag, message, t); if (BuildConfig.DEBUG) Log.e(tag, message, t); }

    private static synchronized void add(String level, String tag, String message, Throwable t) {
        String shortTag = tag == null ? "" : tag.replace("Bellota", "");
        String safe = sanitize(message);
        StringBuilder line = new StringBuilder();
        line.append(TIME.format(new Date())).append(' ').append(level).append(' ')
                .append(shortTag).append(": ").append(safe);
        if (t != null) line.append(" [").append(t.getClass().getSimpleName()).append(']');
        LINES.addLast(line.toString());
        while (LINES.size() > MAX_LINES) LINES.removeFirst();
        persist();
    }

    private static String sanitize(String value) {
        if (value == null) return "";
        String safe = value.replace('\\n', ' ').replace('\\r', ' ').replace('\\t', ' ');
        safe = safe.replaceAll("(?i)(AIza[0-9A-Za-z_-]{20,}|sk-[0-9A-Za-z_-]{10,}|Bearer\\s+[^\\s]+)", "[REDACTED]");
        return safe.length() > 700 ? safe.substring(0, 700) + "…" : safe;
    }

    private static synchronized void persist() {
        if (appContext == null) return;
        StringBuilder out = new StringBuilder();
        for (String line : LINES) out.append(line).append('\\n');
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_LINES, out.toString()).apply();
    }

    public static synchronized String dump() {
        if (!BuildConfig.DEBUG && !TEMPORARY_DIAGNOSTICS_ENABLED) return "";
        StringBuilder out = new StringBuilder();
        for (String line : LINES) out.append(line).append('\\n');
        return out.toString();
    }

    public static synchronized void clear() {
        LINES.clear();
        persist();
        i("BellotaDiagnostic", "Historial de diagnóstico borrado por el usuario.");
    }
}
