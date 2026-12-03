package com.bellota.mascota.voice;

import com.bellota.mascota.core.DebugLog;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.ConnectivityManager.NetworkCallback;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import com.bellota.mascota.R;
import com.bellota.mascota.voice.auth.SecureTokenStore;
import com.bellota.mascota.voice.provider.OpenAIRealtimeWebRtcProvider;
import com.bellota.mascota.voice.provider.GeminiLiveProvider;
import com.bellota.mascota.voice.provider.VoiceProvider;
import com.bellota.mascota.voice.provider.VoiceProviderManager;


import java.util.HashSet;
import java.util.Set;

/**
 * Owns the online voice session independently of MainActivity.
 * The foreground notification makes microphone use visible and provides an explicit stop action.
 */
public final class VoiceSessionService extends Service {
    public static final String ACTION_START = "com.bellota.mascota.voice.session.START";
    public static final String ACTION_STOP = "com.bellota.mascota.voice.session.STOP";
    public static final String ACTION_TOOL_RESULT = "com.bellota.mascota.voice.session.TOOL_RESULT";
    public static final String ACTION_EVENT = "com.bellota.mascota.voice.session.EVENT";
    public static final String EXTRA_BACKEND_URL = "backend_url";
    public static final String EXTRA_INSTRUCTIONS = "instructions";
    public static final String EXTRA_TOOLS = "tools";
    public static final String EXTRA_VOICE = "voice";
    public static final String EXTRA_LOCALE = "locale";
    /** Motor elegido manualmente por el usuario: "openai" o "gemini". */
    public static final String EXTRA_PROVIDER_CHOICE = "provider_choice";
    public static final String PROVIDER_OPENAI = "openai";
    public static final String PROVIDER_GEMINI = "gemini";
    public static final String EXTRA_EVENT = "event";
    public static final String EXTRA_STATE = "state";
    public static final String EXTRA_DETAIL = "detail";
    public static final String EXTRA_PROVIDER = "provider";
    public static final String EXTRA_TEXT = "text";
    public static final String EXTRA_FINAL = "final";
    public static final String EXTRA_CALL_ID = "call_id";
    public static final String EXTRA_TOOL_NAME = "tool_name";
    public static final String EXTRA_ARGUMENTS = "arguments";
    public static final String EXTRA_RESULT = "result";
    public static final String EXTRA_IS_ERROR = "is_error";

    private static volatile VoiceSessionService instance;
    private static final String CHANNEL_ID = "bellota_online_voice";
    private static final int NOTIFICATION_ID = 2402;
    private static final String PREFS = "bellota_voice_session";
    private static final String KEY_ACTIVE = "active";
    private static final String KEY_PENDING_CALLS = "pending_tool_calls";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Set<String> pendingToolCalls = new HashSet<>();
    private volatile VoiceProviderManager manager;
    private ConnectivityManager connectivityManager;
    private PowerManager.WakeLock wakeLock;
    private NetworkCallback networkCallback;
    private String backendUrl;
    private String instructions;
    private String toolsJson;
    private String voice;
    private String locale;
    private String providerChoice = PROVIDER_OPENAI;
    private volatile boolean started;
    private boolean connecting;
    private boolean foreground;
    private boolean skipProviderConnectionForLifecycleTest;

    public static void start(Context context, String backendUrl, String instructions,
                             String toolsJson, String voice, String locale) {
        start(context, backendUrl, instructions, toolsJson, voice, locale, PROVIDER_OPENAI);
    }

    /** Conexión manual: se conecta únicamente el motor indicado, sin failover ni reintentos automáticos. */
    public static void start(Context context, String backendUrl, String instructions,
                             String toolsJson, String voice, String locale, String providerChoice) {
        startInternal(context, backendUrl, instructions, toolsJson, voice, locale, providerChoice, false);
    }

    /** Starts an isolated lifecycle-test session without opening a real provider connection. */
    static void startForLifecycleTest(Context context, String backendUrl, String instructions,
                                      String toolsJson, String voice, String locale) {
        startInternal(context, backendUrl, instructions, toolsJson, voice, locale, PROVIDER_OPENAI, true);
    }

    private static void startInternal(Context context, String backendUrl, String instructions,
                                      String toolsJson, String voice, String locale,
                                      String providerChoice, boolean skipProviderConnection) {
        Intent intent = new Intent(context, VoiceSessionService.class);
        intent.setAction(ACTION_START);
        intent.putExtra(EXTRA_BACKEND_URL, backendUrl);
        intent.putExtra(EXTRA_INSTRUCTIONS, instructions);
        intent.putExtra(EXTRA_TOOLS, toolsJson);
        intent.putExtra(EXTRA_VOICE, voice);
        intent.putExtra(EXTRA_LOCALE, locale);
        intent.putExtra(EXTRA_PROVIDER_CHOICE, PROVIDER_GEMINI.equals(providerChoice) ? PROVIDER_GEMINI : PROVIDER_OPENAI);
        intent.putExtra("lifecycle_test_skip_provider", skipProviderConnection);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent);
        else context.startService(intent);
    }

    public static void restoreIfActive(Context context) {
        restoreIfActiveInternal(context, false);
    }

    static void restoreIfActiveForLifecycleTest(Context context) {
        restoreIfActiveInternal(context, true);
    }

    private static void restoreIfActiveInternal(Context context, boolean skipProviderConnection) {
        if (!isActive(context)) return;
        Intent intent = new Intent(context, VoiceSessionService.class);
        intent.setAction("com.bellota.mascota.voice.session.RESTORE");
        intent.putExtra("lifecycle_test_skip_provider", skipProviderConnection);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent);
        else context.startService(intent);
    }

    public static void stop(Context context) {
        Intent intent = new Intent(context, VoiceSessionService.class);
        intent.setAction(ACTION_STOP);
        context.startService(intent);
    }

    public static boolean isActive(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, MODE_PRIVATE)
                .getBoolean(KEY_ACTIVE, false);
    }

    public static boolean isServiceRunning() {
        VoiceSessionService owner = instance;
        return owner != null && owner.started;
    }

    public static boolean isForegroundRunning() {
        VoiceSessionService owner = instance;
        return owner != null && owner.foreground;
    }

    public static boolean isToolCallCurrent(Context context, String callId) {
        VoiceSessionService owner = instance;
        return owner != null && owner.manager != null
                && owner.manager.isToolCallCurrent(callId);
    }

    public static void sendToolResult(Context context, String callId, String result, boolean isError) {
        VoiceSessionService owner = instance;
        if (owner == null || !owner.started) return;
        Intent intent = new Intent(context, VoiceSessionService.class);
        intent.setAction(ACTION_TOOL_RESULT);
        intent.putExtra(EXTRA_CALL_ID, callId);
        intent.putExtra(EXTRA_RESULT, result);
        intent.putExtra(EXTRA_IS_ERROR, isError);
        context.startService(intent);
    }

    @Override public void onCreate() {
        super.onCreate();

        // A startForegroundService() launch has a short deadline. Promote immediately
        // in onCreate(), before logging, network callbacks, or other initialization.
        // Keep the onStartCommand() call as an idempotent safeguard for every action.
        createNotificationChannel();
        ensureForeground();

        DebugLog.initialize(getApplicationContext());
        DebugLog.i("BellotaOnline", "Servicio de sesión online creado y promovido a foreground.");
        instance = this;
        PowerManager powerManager = (PowerManager) getSystemService(POWER_SERVICE);
        if (powerManager != null) {
            wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Bellota:VoiceSession");
            wakeLock.setReferenceCounted(false);
        }
        connectivityManager = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        registerNetworkCallback();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        // Any command may arrive from startForegroundService(), including STOP and tool results.
        // Promote before branching so no early return can violate Android 8+'s deadline.
        ensureForeground();
        String action = intent == null ? ACTION_START : intent.getAction();
        skipProviderConnectionForLifecycleTest = intent != null
                && intent.getBooleanExtra("lifecycle_test_skip_provider", false);
        if (ACTION_STOP.equals(action)) {
            stopSession(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_TOOL_RESULT.equals(action)) {
            String callId = intent == null ? null : intent.getStringExtra(EXTRA_CALL_ID);
            boolean pending;
            synchronized (pendingToolCalls) { pending = callId != null && pendingToolCalls.remove(callId); }
            removePersistedPendingCall(callId);
            if (pending && manager != null
                    && manager.isToolCallCurrent(callId)) {
                manager.sendToolResult(callId, intent.getStringExtra(EXTRA_RESULT),
                        intent.getBooleanExtra(EXTRA_IS_ERROR, false));
            }
            return START_STICKY;
        }
        // Keystore I/O and config restoration happen only after the notification is visible.
        if (intent != null && ACTION_START.equals(action)) {
            backendUrl = intent.getStringExtra(EXTRA_BACKEND_URL);
            instructions = intent.getStringExtra(EXTRA_INSTRUCTIONS);
            toolsJson = intent.getStringExtra(EXTRA_TOOLS);
            voice = intent.getStringExtra(EXTRA_VOICE);
            locale = intent.getStringExtra(EXTRA_LOCALE);
            providerChoice = PROVIDER_GEMINI.equals(intent.getStringExtra(EXTRA_PROVIDER_CHOICE))
                    ? PROVIDER_GEMINI : PROVIDER_OPENAI;
            try { persistConfig(); }
            catch (Exception storageError) {
                emit("state", VoiceProvider.State.CLOSED.name(),
                        "No se pudo proteger la configuración de recuperación. La sesión online no se inició.", null);
                setActiveFlag(false);
                new VoiceSessionConfigStore(this).clear();
                stopSession(true);
                stopSelf();
                return START_NOT_STICKY;
            }
        } else if (backendUrl == null) {
            restoreConfig();
        }
        if (!hasConfig()) {
            setActiveFlag(false);
            stopSession(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        started = true;
        // Do not take the microphone away from local recognition while credentials
        // are being requested or while providers are unavailable. The local service
        // is stopped only after an online provider reports CONNECTED.
        // Una elección explícita del usuario siempre reemplaza la sesión anterior.
        boolean explicitStart = intent != null && ACTION_START.equals(action);
        if (explicitStart || manager == null) {
            if (!skipProviderConnectionForLifecycleTest) connectFreshManager();
            else DebugLog.i("BellotaOnline", "Sesión de ciclo de vida restaurada sin abrir un motor real.");
        }
        return START_STICKY;
    }

    private boolean hasConfig() {
        return backendUrl != null && backendUrl.startsWith("https://")
                && instructions != null && toolsJson != null && voice != null && locale != null;
    }

    private void persistConfig() throws Exception {
        new VoiceSessionConfigStore(this).save(new VoiceSessionConfigStore.Config(
                backendUrl, instructions, toolsJson, voice, locale, providerChoice));
        if (!setActiveFlag(true)) throw new IllegalStateException("No se pudo persistir el estado de sesión activa.");
    }

    private boolean setActiveFlag(boolean active) {
        return getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_ACTIVE, active).commit();
    }

    private void restoreConfig() {
        DebugLog.i("BellotaOnline", "Comienza la recuperación de la configuración de sesión.");
        if (!getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_ACTIVE, false)) {
            DebugLog.w("BellotaOnline", "No hay una sesión marcada como recuperable.");
            return;
        }
        VoiceSessionConfigStore.Config config = new VoiceSessionConfigStore(this).load();
        if (config == null) {
            DebugLog.e("BellotaOnline", "No se pudo descifrar o recuperar la configuración persistida.");
            setActiveFlag(false);
            return;
        }
        backendUrl = config.backendUrl;
        instructions = config.instructions;
        toolsJson = config.toolsJson;
        voice = config.voice;
        locale = config.locale;
        providerChoice = PROVIDER_GEMINI.equals(config.provider) ? PROVIDER_GEMINI : PROVIDER_OPENAI;
        DebugLog.i("BellotaOnline", "Configuración de sesión recuperada correctamente; motor=" + providerChoice + ".");
    }

    private static String providerLabel(String choice) {
        return PROVIDER_GEMINI.equals(choice) ? "Gemini Live" : "OpenAI Realtime";
    }

    private static String describeFailure(VoiceProvider.Failure failure) {
        if (failure == null) return "error desconocido";
        switch (failure) {
            case AUTHENTICATION: return "autenticación";
            case NETWORK: return "red";
            case QUOTA: return "cuota";
            case RATE_LIMIT: return "límite de solicitudes";
            case PROVIDER: return "error del proveedor";
            case AUDIO: return "audio";
            case CONFIGURATION: return "configuración";
            case SESSION_EXPIRED: return "sesión vencida";
            default: return "error desconocido";
        }
    }

    /** Cierra la sesión por completo, informa el motivo y devuelve la escucha a la voz local. */
    private void closeWithMessage(String message, String providerId) {
        stopSession(true);
        emit("state", VoiceProvider.State.CLOSED.name(), message, providerId);
        stopSelf();
    }

    private void connectFreshManager() {
        if (!started) return;
        final String choice = providerChoice;
        final String motor = providerLabel(choice);
        if (!hasInternet()) {
            DebugLog.e("BellotaOnline", "Sin conexión a internet al iniciar " + motor + ".");
            closeWithMessage(motor + ": no hay conexión a internet. Se mantiene la voz local.", null);
            return;
        }
        acquireWakeLock();
        VoiceProviderManager old = manager;
        manager = null;
        if (old != null) old.disconnect();
        synchronized (pendingToolCalls) { pendingToolCalls.clear(); }
        clearPersistedPendingCalls();

        connecting = true;
        // Keep local speech recognition active during connection attempts.
        // The CONNECTED callback below is the only point that transfers mic ownership.
        SecureTokenStore secureTokenStore = new SecureTokenStore(getApplicationContext());
        final VoiceProvider chosen;
        try {
            chosen = PROVIDER_GEMINI.equals(choice)
                    ? new GeminiLiveProvider(getApplicationContext(), backendUrl, secureTokenStore)
                    : new OpenAIRealtimeWebRtcProvider(getApplicationContext(), backendUrl, secureTokenStore);
        } catch (RuntimeException creationError) {
            DebugLog.e("BellotaOnline", "No se pudo crear el proveedor " + motor + ": " + creationError, creationError);
            closeWithMessage(motor + ": no se pudo inicializar (" + creationError.getMessage() + ").", null);
            return;
        }
        final VoiceProviderManager[] holder = new VoiceProviderManager[1];
        // Un único proveedor: Bellota no cambia de motor ni reintenta por su cuenta.
        VoiceProviderManager next = new VoiceProviderManager(chosen, null,
                new VoiceProviderManager.Listener() {
                    @Override public void onStateChanged(VoiceProvider.State state, String providerId, String detail) {
                        if (manager != holder[0]) return;
                        emit("state", state.name(), detail, providerId);
                        if (state == VoiceProvider.State.RECONNECTING) {
                            synchronized (pendingToolCalls) { pendingToolCalls.clear(); }
                            clearPersistedPendingCalls();
                        }
                        updateNotification(detail == null ? state.name() : detail);
                        if (state == VoiceProvider.State.CONNECTED) { connecting = false; VoiceRecognitionService.stop(VoiceSessionService.this); acquireWakeLock(); }
                    }
                    @Override public void onUserTranscript(String text, boolean isFinal) {
                        emitText("user_transcript", text, isFinal);
                    }
                    @Override public void onAssistantTranscript(String text, boolean isFinal) {
                        emitText("assistant_transcript", text, isFinal);
                    }
                    @Override public void onAudioOutput(byte[] audio, int sampleRateHz, int channels) { }
                    @Override public void onAssistantSpeaking(boolean speaking) {
                        emit("speaking", Boolean.toString(speaking), null, null);
                    }
                    @Override public void onToolCall(String callId, String name, String argumentsJson) {
                        if (manager != holder[0] || !manager.isToolCallCurrent(callId)) return;
                        synchronized (pendingToolCalls) { pendingToolCalls.add(callId); }
                        persistPendingCall(callId);
                        Intent event = baseEvent("tool_call");
                        event.putExtra(EXTRA_CALL_ID, callId);
                        event.putExtra(EXTRA_TOOL_NAME, name);
                        event.putExtra(EXTRA_ARGUMENTS, argumentsJson);
                        sendBroadcast(event);
                        handler.postDelayed(() -> {
                            boolean stillPending;
                            synchronized (pendingToolCalls) { stillPending = pendingToolCalls.remove(callId); }
                            removePersistedPendingCall(callId);
                            VoiceProviderManager current = manager;
                            if (stillPending && current != null && current.isToolCallCurrent(callId))
                                current.sendToolResult(callId,
                                        "La interfaz de Bellota no está disponible para ejecutar esta acción en este momento.", true);
                        }, 25000L);
                    }
                    /** Con un solo proveedor, "fallback" significa: el motor elegido falló. Se informa y se cierra. */
                    @Override public void onLocalFallbackRequested(VoiceProvider.Failure reason, String detail) {
                        final String message = motor + " falló (" + describeFailure(reason) + "): "
                                + (detail == null || detail.trim().isEmpty() ? "sin detalle." : detail.trim());
                        DebugLog.e("BellotaVoice", "Motor elegido=" + chosen.getProviderId()
                                + "; motivo=" + reason + (detail == null ? "" : "; detalle=" + detail));
                        handler.post(() -> {
                            if (manager != holder[0]) return;
                            closeWithMessage(message, chosen.getProviderId());
                        });
                    }
                });
        holder[0] = next;
        manager = next;
        VoiceProvider.SessionConfig config = new VoiceProvider.SessionConfig(
                locale, voice, instructions, toolsJson, 48000);
        DebugLog.i("BellotaOnline", "Conexión manual solicitada: motor=" + motor + "; idioma=" + locale + ".");
        next.connect(config);
    }

    private boolean hasInternet() {
        if (connectivityManager == null) return true;
        if (Build.VERSION.SDK_INT >= 23) {
            Network network = connectivityManager.getActiveNetwork();
            NetworkCapabilities capabilities = network == null ? null
                    : connectivityManager.getNetworkCapabilities(network);
            return capabilities != null && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        }
        android.net.NetworkInfo info = connectivityManager.getActiveNetworkInfo();
        return info != null && info.isConnected();
    }

    private void registerNetworkCallback() {
        if (connectivityManager == null || Build.VERSION.SDK_INT < 24) return;
        // Solo diagnóstico: Bellota no reconecta por su cuenta. Si la red cae, el motor informa
        // su propio fallo y la sesión se cierra; el usuario vuelve a conectar manualmente.
        networkCallback = new NetworkCallback() {
            @Override public void onLost(Network network) {
                DebugLog.w("BellotaOnline", "Se perdió la red predeterminada mientras el servicio estaba "
                        + (started ? "activo." : "inactivo."));
            }
        };
        try { connectivityManager.registerDefaultNetworkCallback(networkCallback); }
        catch (RuntimeException ignored) { networkCallback = null; }
    }

    private void stopSession(boolean resumeLocal) {
        started = false;
        connecting = false;
        handler.removeCallbacksAndMessages(null);
        releaseWakeLock();
        if (manager != null) manager.disconnect();
        manager = null;
        synchronized (pendingToolCalls) { pendingToolCalls.clear(); }
        clearPersistedPendingCalls();
        setActiveFlag(false);
        if (resumeLocal) {
            new VoiceSessionConfigStore(this).clear();
            VoiceRecognitionService.resume(this);
        }
        if (foreground) stopForeground(true);
        foreground = false;
    }

    private void persistPendingCall(String callId) {
        if (callId == null || callId.isEmpty()) return;
        android.content.SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        Set<String> copy = new HashSet<>(prefs.getStringSet(KEY_PENDING_CALLS, new HashSet<>()));
        copy.add(callId);
        prefs.edit().putStringSet(KEY_PENDING_CALLS, copy).apply();
    }

    private void removePersistedPendingCall(String callId) {
        if (callId == null || callId.isEmpty()) return;
        android.content.SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        Set<String> copy = new HashSet<>(prefs.getStringSet(KEY_PENDING_CALLS, new HashSet<>()));
        copy.remove(callId);
        prefs.edit().putStringSet(KEY_PENDING_CALLS, copy).apply();
    }

    private void clearPersistedPendingCalls() {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().remove(KEY_PENDING_CALLS).apply();
    }

    private void acquireWakeLock() {
        try { if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire(); }
        catch (RuntimeException ignored) { }
    }

    private void releaseWakeLock() {
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); }
        catch (RuntimeException ignored) { }
    }

    private void ensureForeground() {
        if (foreground) return;
        Intent stop = new Intent(this, VoiceSessionService.class);
        stop.setAction(ACTION_STOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pending = PendingIntent.getService(this, 1, stop, flags);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID) : new Notification.Builder(this);
        Notification notification = builder.setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Bellota mantiene la voz online")
                .setContentText("Micrófono activo. Usá Detener para cerrar la sesión.")
                .setCategory(Notification.CATEGORY_SERVICE).setOngoing(true)
                .setPriority(Notification.PRIORITY_LOW)
                .addAction(android.R.drawable.ic_media_pause, "Detener", pending).build();
        startForeground(NOTIFICATION_ID, notification);
        foreground = true;
    }

    private void updateNotification(String detail) {
        if (!foreground) return;
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager == null) return;
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID) : new Notification.Builder(this);
        Intent stop = new Intent(this, VoiceSessionService.class);
        stop.setAction(ACTION_STOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pending = PendingIntent.getService(this, 1, stop, flags);
        manager.notify(NOTIFICATION_ID, builder.setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Bellota mantiene la voz online")
                .setContentText(detail == null ? "Micrófono activo." : detail)
                .setCategory(Notification.CATEGORY_SERVICE).setOngoing(true)
                .addAction(android.R.drawable.ic_media_pause, "Detener", pending).build());
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager == null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                "Voz online de Bellota", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Indica cuándo Bellota mantiene activa una conversación online.");
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
    }

    private Intent baseEvent(String event) {
        Intent intent = new Intent(ACTION_EVENT);
        intent.setPackage(getPackageName());
        intent.putExtra(EXTRA_EVENT, event);
        return intent;
    }

    private void emit(String event, String state, String detail, String provider) {
        if ("state".equals(event)) {
            String diagnostic = "provider=" + (provider == null ? "n/a" : provider)
                    + "; state=" + (state == null ? "n/a" : state)
                    + (detail == null ? "" : "; detail=" + detail);
            if (VoiceProvider.State.RECONNECTING.name().equals(state)) {
                DebugLog.w("BellotaVoice", diagnostic);
            } else if (VoiceProvider.State.CLOSED.name().equals(state)
                    && detail != null && !detail.equals("Sesión de voz cerrada.")) {
                DebugLog.e("BellotaVoice", diagnostic);
            } else {
                DebugLog.i("BellotaVoice", diagnostic);
            }
        }
        Intent intent = baseEvent(event);
        if (state != null) intent.putExtra(EXTRA_STATE, state);
        if (detail != null) intent.putExtra(EXTRA_DETAIL, detail);
        if (provider != null) intent.putExtra(EXTRA_PROVIDER, provider);
        sendBroadcast(intent);
    }

    private void emitText(String event, String text, boolean isFinal) {
        if (text == null || text.trim().isEmpty()) return;
        Intent intent = baseEvent(event);
        intent.putExtra(EXTRA_TEXT, text);
        intent.putExtra(EXTRA_FINAL, isFinal);
        sendBroadcast(intent);
    }

    @Override public void onDestroy() {
        DebugLog.i("BellotaOnline", "Servicio de sesión online detenido.");
        // Unexpected service teardown must not erase the encrypted restart configuration.
        // START_STICKY or the next Activity resume can recreate the owner.
        if (started) {
            // Keep the owner visible as running until Android has completed teardown.
            // A recovery start issued while onDestroy() is still executing can otherwise
            // be delivered to this dying instance, whose foreground flag is still true.
            connecting = false;
            handler.removeCallbacksAndMessages(null);
            if (manager != null) manager.disconnect();
            manager = null;
            synchronized (pendingToolCalls) { pendingToolCalls.clear(); }
            clearPersistedPendingCalls();
        }
        releaseWakeLock();
        if (connectivityManager != null && networkCallback != null) {
            try { connectivityManager.unregisterNetworkCallback(networkCallback); }
            catch (RuntimeException ignored) { }
        }
        // Publish the owner as absent only after teardown is complete. A subsequent
        // startForegroundService() will then create a fresh instance and call onCreate().
        if (instance == this) instance = null;
        started = false;
        foreground = false;
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
