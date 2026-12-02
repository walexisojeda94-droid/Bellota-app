package com.bellota.mascota;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.media.AudioManager;
import android.os.BatteryManager;
import java.text.SimpleDateFormat;
import java.util.Date;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.MotionEvent;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.Toast;
import com.bellota.mascota.core.DebugLog;
import com.bellota.mascota.core.PetLife;
import com.bellota.mascota.core.PetMemory;
import com.bellota.mascota.core.AutonomousBehavior;
import com.bellota.mascota.local.OfflineReplies;
import com.bellota.mascota.local.LocalConversationEngine;
import com.bellota.mascota.local.Reply;
import com.bellota.mascota.local.Utterance;
import com.bellota.mascota.local.VoiceCommandIntent;
import com.bellota.mascota.ui.EyePetView;
import com.bellota.mascota.voice.VoiceRecognitionService;
import com.bellota.mascota.voice.VoiceEventsReceiver;
import com.bellota.mascota.voice.VoiceSessionService;
import com.bellota.mascota.voice.LocalVoice;
import com.bellota.mascota.voice.provider.VoiceProvider;
import com.bellota.mascota.voice.provider.VoiceProviderManager;
import com.bellota.mascota.voice.auth.SecureTokenStore;
import com.bellota.mascota.weather.WeatherService;
import com.bellota.mascota.voice.tools.BellotaToolCatalog;
import org.json.JSONArray;
import org.json.JSONObject;
import com.bellota.mascota.local.ConversationMemory;
import com.bellota.mascota.local.PetVoiceLines;
import com.bellota.mascota.ui.PlayfieldView;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class MainActivity extends Activity implements SensorEventListener {
    private static final int MICROPHONE_PERMISSION = 41;
    private static final int LOCATION_PERMISSION = 42;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService toolCallExecutor = Executors.newFixedThreadPool(3, r -> {
        Thread thread = new Thread(r, "Bellota-ToolCall");
        thread.setDaemon(true);
        return thread;
    });
    private final OfflineReplies offlineReplies = new OfflineReplies();
    private LocalConversationEngine conversationEngine;
    private EyePetView eyes;
    private FrameLayout petRoot;
    private LocalVoice localVoice;
    private boolean onlineVoiceConnecting;
    private volatile android.widget.TextView onlineVoiceStatusView;
    private volatile Runnable onlineEngineRefresh;
    /** Motor online elegido manualmente ("openai" / "gemini"); null = voz local. */
    private volatile String selectedOnlineEngine;
    private volatile String lastOnlineVoiceState = VoiceProvider.State.IDLE.name();
    private volatile String lastOnlineVoiceProvider;
    private volatile String lastOnlineVoiceDetail;
    private PetLife petLife;
    private AutonomousBehavior autonomy;
    private PetMemory petMemory;
    private long touchStartedAt;
    private float touchStartX, touchStartY, touchPressure;
    private boolean paused;
    private long lastVoiceDiagnosticToastAt;
    private boolean voiceReceiverRegistered;
    private boolean localRecognitionPaused;
    private final VoiceEventsReceiver voiceEventsReceiver = new VoiceEventsReceiver(
            new VoiceEventsReceiver.Listener() {
                @Override public void onRecognized(String text) { handleVoiceCommand(text); }
                @Override public void onStatus(String status) { handleVoiceStatus(status); }
                @Override public void onStopped() {
                    // Detener el reconocedor local es parte del traspaso al micrófono online.
                    // No debe cerrar VoiceSessionService ni cancelar OpenAI Realtime.
                    localRecognitionPaused = false;
                }
                @Override public void onSessionEvent(Intent intent) { handleOnlineVoiceEvent(intent); }
            });
    private boolean soundEnabled = true;
    private boolean waitingForWeatherPermission;
    private boolean weatherRequestPending;
    private PlayfieldView playfield;
    private final PetVoiceLines lines = new PetVoiceLines();
    private final java.util.Random rnd = new java.util.Random();
    private long busyUntil;
    private Runnable pendingSleepTask;
    private String pendingSleepReason;
    private boolean hideSeekActive;
    private int hideSeekToken;
    private long lastMumbleAt;
    private SensorManager sensorManager;
    private Sensor lightSensor;
    private boolean lightTheme;
    private long lastThemeChange;
    private final Runnable autonomousRoutine = new Runnable() {
        @Override public void run() {
            long delay = 14000L + (long) (Math.random() * 12000L);
            if (eyes != null && autonomy != null && !isFinishing() && !paused) {
                if (autonomy.isSleeping()) delay = 60000L; // dormida solo revisa si ya recuperó fuerzas
                runAutonomousTick();
            }
            handler.postDelayed(this, delay);
        }
    };

    private final Runnable performanceSampler = new Runnable() {
        @Override public void run() {
            if (paused || isFinishing() || isDestroyed()) return;
            DebugLog.i("BellotaPerformance", com.bellota.mascota.core.PerformanceSnapshot.capture(MainActivity.this));
            handler.postDelayed(this, 60000L);
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        DebugLog.initialize(getApplicationContext());
        DebugLog.i("BellotaLifecycle", "MainActivity onCreate; app=" + BuildConfig.VERSION_NAME + "; Android API=" + android.os.Build.VERSION.SDK_INT + "; dispositivo=" + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL);
        petLife = new PetLife(this);
        autonomy = new AutonomousBehavior(this);
        petMemory = new PetMemory(this);
        conversationEngine = new LocalConversationEngine(this);
        petMemory.remember("inicio", "Bellota inició una nueva sesión.");
        enterImmersiveMode();
        setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);
        buildPetScreen();
        applySleepVisuals();
        localVoice = new LocalVoice(this, (ready, detail) -> {
            if (detail != null) DebugLog.i("BellotaTTS", detail);
            if (!ready && !isFinishing()) {
                Toast.makeText(MainActivity.this, detail == null
                        ? "No hay una voz española disponible en el dispositivo." : detail,
                        Toast.LENGTH_LONG).show();
            }
        });
        localVoice.setOnSpeechFinished(() -> {
            if (!isFinishing()) resumeLocalRecognition();
        });
        setupAmbientTheme();
        registerVoiceReceiver();
        requestMicrophonePermission();
        handler.postDelayed(autonomousRoutine, 1800L);
    }

    private int dp(float value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private android.graphics.drawable.Drawable makeAuthButtonBackground() {
        android.graphics.drawable.GradientDrawable drawable = new android.graphics.drawable.GradientDrawable();
        drawable.setColor(0xCC173B3B);
        drawable.setCornerRadius(dp(18));
        drawable.setStroke(dp(1), 0xFF00BFA6);
        return drawable;
    }

    /** Muestra el diálogo de vinculación. La voz local continúa funcionando sin cambios. */
    private void showOnlinePairingDialog() {
        final String backendUrl = getString(R.string.backend_base_url).trim();
        final boolean configured = backendUrl.startsWith("https://");
        final SecureTokenStore tokenStore = new SecureTokenStore(getApplicationContext());
        final boolean paired = tokenStore.hasAccessKey();

        android.widget.LinearLayout panel = new android.widget.LinearLayout(this);
        panel.setOrientation(android.widget.LinearLayout.VERTICAL);
        panel.setPadding(dp(22), dp(12), dp(22), dp(4));

        android.widget.TextView explanation = new android.widget.TextView(this);
        explanation.setText(paired
                ? "Este teléfono ya tiene guardada la clave fija de Bellota."
                : "Ingresá la clave fija que configuraste en Cloudflare. Se guarda en este teléfono y no vence automáticamente.");
        explanation.setTextColor(0xFFE7EEEE);
        explanation.setTextSize(14f);
        panel.addView(explanation);

        android.widget.CheckBox shareMemory = new android.widget.CheckBox(this);
        shareMemory.setText("Permitir que la voz online use recuerdos relevantes");
        shareMemory.setTextColor(0xFFE7EEEE);
        shareMemory.setTextSize(13f);
        shareMemory.setButtonTintList(android.content.res.ColorStateList.valueOf(0xFF00BFA6));
        shareMemory.setChecked(memory() != null && memory().isOnlineMemorySharingEnabled());
        shareMemory.setOnCheckedChangeListener((button, checked) -> {
            ConversationMemory currentMemory = memory();
            if (currentMemory != null) currentMemory.setOnlineMemorySharingEnabled(checked);
        });
        panel.addView(shareMemory);

        android.widget.TextView privacyNote = new android.widget.TextView(this);
        privacyNote.setText("Desactivado por defecto. Si lo activás, se comparte un resumen limitado de nombre, apodos, gustos no sensibles y continuidad pendiente. El diario cifrado y las transcripciones guardadas no se envían como memoria.");
        privacyNote.setTextColor(0xFFB7C8C8);
        privacyNote.setTextSize(11f);
        panel.addView(privacyNote);

        android.widget.Button clearMemoryButton = new android.widget.Button(this);
        clearMemoryButton.setText("Borrar recuerdos locales");
        clearMemoryButton.setTextColor(0xFFFFC0B8);
        clearMemoryButton.setOnClickListener(v -> new android.app.AlertDialog.Builder(this)
                .setTitle("Borrar recuerdos de Bellota")
                .setMessage("Se eliminarán el diario cifrado, los recuerdos semánticos y las copias locales bloqueadas. Esta acción no se puede deshacer.")
                .setNegativeButton("Cancelar", null)
                .setPositiveButton("Borrar", (confirm, which) -> {
                    clearMemoryButton.setEnabled(false);
                    disconnectOnlineVoice();
                    VoiceRecognitionService.stop(MainActivity.this);
                    new Thread(() -> {
                        boolean semanticCleared = conversationEngine == null
                                || conversationEngine.clearMemory();
                        if (petMemory != null) petMemory.clear();
                        boolean journalCleared = petMemory == null;
                        if (petMemory != null) {
                            try {
                                journalCleared = PetMemory.awaitPendingWrites(10000L)
                                        && PetMemory.wasLastClearSuccessful();
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                journalCleared = false;
                            }
                        }
                        final boolean success = semanticCleared && journalCleared;
                        runOnUiThread(() -> {
                            if (isFinishing() || isDestroyed()) return;
                            clearMemoryButton.setEnabled(true);
                            shareMemory.setChecked(false);
                            VoiceRecognitionService.resume(MainActivity.this);
                            Toast.makeText(MainActivity.this,
                                    success ? "Recuerdos locales eliminados." : "No se pudo confirmar el borrado completo. Revisá el almacenamiento.",
                                    Toast.LENGTH_LONG).show();
                        });
                    }, "Bellota-MemoryDelete").start();
                }).show());
        panel.addView(clearMemoryButton);

        android.widget.EditText codeInput = new android.widget.EditText(this);
        codeInput.setSingleLine(true);
        codeInput.setHint("Clave fija de Bellota");
        codeInput.setTextColor(0xFFFFFFFF);
        codeInput.setHintTextColor(0xFF9BAEAE);
        codeInput.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        codeInput.setLetterSpacing(0.12f);
        codeInput.setVisibility(paired ? View.GONE : View.VISIBLE);
        android.widget.LinearLayout.LayoutParams codeParams = new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
        codeParams.topMargin = dp(14);
        panel.addView(codeInput, codeParams);

        android.widget.TextView status = new android.widget.TextView(this);
        status.setText(!configured
                ? "Falta configurar BELLOTA_ACCESS_KEY y al menos un proveedor en Cloudflare. La voz local sigue disponible."
                : paired ? "Clave guardada en este teléfono. Elegí un motor: OpenAI, Gemini o voz local. La conexión es manual."
                : "Servicio configurado. Ingresá tu clave fija para vincular este teléfono.");
        status.setTextColor(configured ? 0xFF9ED8C8 : 0xFFFFD18A);
        status.setTextSize(12f);
        android.widget.LinearLayout.LayoutParams statusParams = new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
        statusParams.topMargin = dp(10);
        panel.addView(status, statusParams);

        android.widget.TextView engineTitle = new android.widget.TextView(this);
        engineTitle.setText("Motor de voz (conexión manual)");
        engineTitle.setTextColor(0xFFE7EEEE);
        engineTitle.setTextSize(13f);
        android.widget.LinearLayout.LayoutParams engineTitleParams = new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
        engineTitleParams.topMargin = dp(14);
        panel.addView(engineTitle, engineTitleParams);

        final android.widget.Button openAiButton = new android.widget.Button(this);
        final android.widget.Button geminiButton = new android.widget.Button(this);
        final android.widget.Button localButton = new android.widget.Button(this);
        panel.addView(openAiButton);
        panel.addView(geminiButton);
        panel.addView(localButton);

        final Runnable refreshEngines = () -> {
            boolean online = onlineVoiceConnecting || VoiceSessionService.isActive(MainActivity.this);
            String engine = online ? currentOnlineEngine() : "local";
            boolean canConnect = configured && tokenStore.hasAccessKey();
            openAiButton.setText(("openai".equals(engine) ? "● " : "") + "OpenAI Realtime");
            geminiButton.setText(("gemini".equals(engine) ? "● " : "") + "Gemini Live");
            localButton.setText(("local".equals(engine) ? "● " : "") + "Voz local");
            openAiButton.setEnabled(canConnect);
            geminiButton.setEnabled(canConnect);
            localButton.setEnabled(true);
        };
        refreshEngines.run();

        android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(this)
                .setTitle("Voz online de Bellota")
                .setView(panel)
                .setNegativeButton("Cerrar", null)
                .setPositiveButton(paired ? "Desvincular" : "Vincular", null)
                .create();
        dialog.setOnDismissListener(ignored -> {
            if (onlineVoiceStatusView == status) onlineVoiceStatusView = null;
            onlineEngineRefresh = null;
        });
        dialog.setOnShowListener(ignored -> {
            android.widget.Button primary = dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE);
            onlineVoiceStatusView = status;
            onlineEngineRefresh = refreshEngines;
            primary.setEnabled(configured);
            refreshEngines.run();
            if (paired && (onlineVoiceConnecting || VoiceSessionService.isActive(this))) {
                status.setText(currentOnlineVoiceStatusText());
            } else if (paired && lastOnlineVoiceDetail != null
                    && VoiceProvider.State.CLOSED.name().equals(lastOnlineVoiceState)) {
                // Muestra el resultado del último intento manual para ver dónde falló.
                status.setText("Último intento: " + lastOnlineVoiceDetail);
                status.setTextColor(isOnlineFailureMessage(lastOnlineVoiceDetail) ? 0xFFFFA6A6 : 0xFF9ED8C8);
            }

            primary.setOnClickListener(v -> {
                if (paired) {
                    if (onlineVoiceConnecting || VoiceSessionService.isActive(this)) disconnectOnlineVoice();
                    primary.setEnabled(false);
                    status.setText("Quitando la clave guardada en este teléfono...");
                    status.setTextColor(0xFF9ED8C8);
                    new Thread(() -> {
                        String message;
                        boolean success = false;
                        try {
                            com.bellota.mascota.voice.auth.BellotaBackendClient client =
                                    new com.bellota.mascota.voice.auth.BellotaBackendClient(backendUrl, tokenStore);
                            client.unpair();
                            message = "Clave eliminada de este teléfono. Los demás dispositivos siguen vinculados.";
                            success = true;
                        } catch (com.bellota.mascota.voice.auth.BellotaBackendClient.BackendException error) {
                            message = error.getMessage();
                        } catch (Exception error) {
                            message = "No se pudo borrar la clave guardada en este teléfono.";
                        }
                        final String result = message;
                        final boolean revoked = success;
                        runOnUiThread(() -> {
                            if (isFinishing() || isDestroyed()) return;
                            status.setText(result);
                            status.setTextColor(revoked ? 0xFF9ED8C8 : 0xFFFFA6A6);
                            refreshEngines.run();
                            if (revoked) {
                                dialog.dismiss();
                                android.widget.Toast.makeText(MainActivity.this,
                                        "Dispositivo revocado correctamente.", android.widget.Toast.LENGTH_LONG).show();
                            } else if (!tokenStore.hasAccessKey()) {
                                dialog.dismiss();
                                android.widget.Toast.makeText(MainActivity.this,
                                        "Abrí nuevamente la opción online para ingresar la clave fija.",
                                        android.widget.Toast.LENGTH_LONG).show();
                            } else {
                                primary.setText("Reintentar revocación");
                                primary.setEnabled(true);
                            }
                        });
                    }, "Bellota-Unpair").start();
                    return;
                }
                String code = codeInput.getText().toString().trim();
                if (code.length() < 8 || code.length() > 256) {
                    codeInput.setError("Ingresá la clave fija (mínimo 8 caracteres).");
                    return;
                }
                primary.setEnabled(false);
                status.setText("Vinculando dispositivo...");
                status.setTextColor(0xFF9ED8C8);
                new Thread(() -> {
                    String result;
                    boolean success = false;
                    try {
                        com.bellota.mascota.voice.auth.BellotaBackendClient client =
                                new com.bellota.mascota.voice.auth.BellotaBackendClient(backendUrl, tokenStore);
                        client.pair(code, android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL);
                        result = "Clave validada y guardada. Bellota queda vinculada en este teléfono sin vencimiento automático.";
                        success = true;
                    } catch (com.bellota.mascota.voice.auth.BellotaBackendClient.BackendException error) {
                        result = error.getMessage();
                    } catch (Exception error) {
                        result = "No se pudo completar la vinculación. Revisá la conexión e intentá nuevamente.";
                    }
                    final String message = result;
                    final boolean successResult = success;
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        status.setText(message);
                        status.setTextColor(successResult ? 0xFF9ED8C8 : 0xFFFFA6A6);
                        if (successResult) {
                            codeInput.setText("");
                            codeInput.setVisibility(View.GONE);
                            explanation.setText("Este teléfono ya tiene guardada la clave fija de Bellota.");
                            primary.setText("Vinculado");
                            primary.setEnabled(false);
                            refreshEngines.run();
                        } else {
                            primary.setEnabled(true);
                        }
                    });
                }, "Bellota-Pairing").start();
            });

            openAiButton.setOnClickListener(v ->
                    selectOnlineEngine(VoiceSessionService.PROVIDER_OPENAI, backendUrl, status, refreshEngines));
            geminiButton.setOnClickListener(v ->
                    selectOnlineEngine(VoiceSessionService.PROVIDER_GEMINI, backendUrl, status, refreshEngines));
            localButton.setOnClickListener(v -> {
                boolean wasOnline = onlineVoiceConnecting || VoiceSessionService.isActive(this);
                selectedOnlineEngine = null;
                lastOnlineVoiceState = VoiceProvider.State.IDLE.name();
                lastOnlineVoiceProvider = null;
                lastOnlineVoiceDetail = null;
                disconnectOnlineVoice(); // el servicio devuelve la escucha al reconocimiento local
                if (!wasOnline) startVoiceCommands();
                status.setText("Voz local activa. Bellota escucha con el reconocimiento del teléfono.");
                status.setTextColor(0xFF9ED8C8);
                refreshEngines.run();
            });
        });
        dialog.show();
    }

    private static String engineLabel(String engine) {
        return VoiceSessionService.PROVIDER_GEMINI.equals(engine) ? "Gemini Live" : "OpenAI Realtime";
    }

    private String currentOnlineEngine() {
        String chosen = selectedOnlineEngine;
        if (chosen != null) return chosen;
        String provider = lastOnlineVoiceProvider;
        return provider != null && provider.toLowerCase(Locale.ROOT).contains("gemini")
                ? VoiceSessionService.PROVIDER_GEMINI : VoiceSessionService.PROVIDER_OPENAI;
    }

    private static boolean isOnlineFailureMessage(String detail) {
        if (detail == null) return false;
        String text = detail.toLowerCase(Locale.ROOT);
        return text.contains("falló") || text.contains("no pudo") || text.contains("no hay conexión")
                || text.contains("no se pudo");
    }

    /** Conexión manual: conecta únicamente el motor elegido; si falla, se informa y no se prueba otro. */
    private void selectOnlineEngine(String engine, String backendUrl, android.widget.TextView status,
                                    Runnable refresh) {
        status.setText("Conectando manualmente con " + engineLabel(engine) + "...");
        status.setTextColor(0xFF9ED8C8);
        connectOnlineVoice(backendUrl, engine, status);
        refresh.run();
    }

    private void connectOnlineVoice(String backendUrl, String engine, android.widget.TextView status) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            status.setText("Falta el permiso de micrófono.");
            status.setTextColor(0xFFFFA6A6);
            return;
        }
        if (!soundEnabled) {
            status.setText("Activá el sonido de Bellota para iniciar la voz online.");
            status.setTextColor(0xFFFFA6A6);
            return;
        }
        try {
            JSONArray tools = buildBellotaTools();
            String instructions = "Sos Bellota, una compañera virtual con personalidad propia. "
                    + "Hablá en español rioplatense natural, con respuestas conversacionales y concisas. "
                    + "Conservá continuidad y contexto. No describas acciones que no realizaste."
                    + (isAsleep()
                        ? " Bellota está dormida: mantené silencio y no ejecutes herramientas hasta escuchar que el usuario te llama diciendo Bellota. Si te llama por tu nombre, despertá y continuá la conversación normalmente."
                        : "")
                    + (conversationEngine == null ? "" : conversationEngine.memoryContextForOnline());
            selectedOnlineEngine = engine;
            lastOnlineVoiceProvider = null;
            lastOnlineVoiceDetail = null;
            lastOnlineVoiceState = VoiceProvider.State.REQUESTING_CREDENTIAL.name();
            onlineVoiceConnecting = true;
            DebugLog.i("BellotaOnlineVoice", "Solicitud manual de conexión: motor="
                    + engineLabel(engine) + "; locale=es-AR; backend HTTPS configurado.");
            VoiceRecognitionService.stop(this);
            VoiceSessionService.start(getApplicationContext(), backendUrl, instructions,
                    tools.toString(), "marin", "es-AR", engine);
        } catch (Exception error) {
            DebugLog.e("BellotaOnlineVoice", "No se pudo solicitar el inicio de "
                    + engineLabel(engine) + ".", error);
            onlineVoiceConnecting = false;
            selectedOnlineEngine = null;
            VoiceRecognitionService.resume(this);
            status.setText("No se pudo iniciar " + engineLabel(engine) + ": " + error.getMessage());
            status.setTextColor(0xFFFFA6A6);
        }
    }

    private void disconnectOnlineVoice() {
        onlineVoiceConnecting = false;
        VoiceSessionService.stop(getApplicationContext());
        // VoiceSessionService resumes the local recognizer after releasing WebRTC audio.
    }

    private void handleOnlineVoiceEvent(Intent intent) {
        String event = intent.getStringExtra(VoiceSessionService.EXTRA_EVENT);
        if ("state".equals(event)) {
            String state = intent.getStringExtra(VoiceSessionService.EXTRA_STATE);
            String detail = intent.getStringExtra(VoiceSessionService.EXTRA_DETAIL);
            String provider = intent.getStringExtra(VoiceSessionService.EXTRA_PROVIDER);
            lastOnlineVoiceState = state == null ? VoiceProvider.State.IDLE.name() : state;
            if (provider != null) lastOnlineVoiceProvider = provider;
            lastOnlineVoiceDetail = detail;
            if (VoiceProvider.State.CONNECTED.name().equals(state)) onlineVoiceConnecting = false;
            else if (VoiceProvider.State.CLOSED.name().equals(state)) {
                onlineVoiceConnecting = false;
                localRecognitionPaused = false;
                // Cerrada la sesión, el motor activo vuelve a ser la voz local (el motivo queda en el detalle).
                if (!VoiceSessionService.isActive(MainActivity.this)) selectedOnlineEngine = null;
            }
            DebugLog.i("BellotaOnlineVoice", "estado=" + state
                    + "; proveedor=" + (provider == null ? "desconocido" : provider)
                    + (detail == null || detail.isEmpty() ? "" : "; detalle=" + detail));
            runOnUiThread(() -> {
                android.widget.TextView statusView = onlineVoiceStatusView;
                if (statusView != null && statusView.isAttachedToWindow())
                    statusView.setText(currentOnlineVoiceStatusText());
                if (statusView != null && statusView.isAttachedToWindow()) {
                    boolean failed = VoiceProvider.State.CLOSED.name().equals(state) && isOnlineFailureMessage(detail);
                    statusView.setTextColor(failed ? 0xFFFFA6A6 : 0xFF9ED8C8);
                }
                Runnable refresh = onlineEngineRefresh;
                if (refresh != null) refresh.run();
            });
            return;
        }
        if ("user_transcript".equals(event)) {
            String text = intent.getStringExtra(VoiceSessionService.EXTRA_TEXT);
            if (intent.getBooleanExtra(VoiceSessionService.EXTRA_FINAL, false)
                    && text != null && !text.trim().isEmpty()) {
                if (conversationEngine != null) conversationEngine.rememberOnlineMessage(text);
                if (petMemory != null) petMemory.remember("voz_usuario", text);
                if (isAsleep() && !isForcedState() && containsWakeWord(simplify(text))) {
                    wakeUp(true, false);
                    userInteracted("attention", false);
                } else if (!isAsleep()) {
                    userInteracted("attention", true);
                    if (eyes != null) eyes.reactToAttention();
                }
            }
            return;
        }
        if ("assistant_transcript".equals(event)) {
            String text = intent.getStringExtra(VoiceSessionService.EXTRA_TEXT);
            if (intent.getBooleanExtra(VoiceSessionService.EXTRA_FINAL, false)
                    && text != null && !text.trim().isEmpty() && petMemory != null)
                petMemory.remember("voz_bellota", text);
            return;
        }
        if ("speaking".equals(event)) {
            boolean speaking = Boolean.parseBoolean(intent.getStringExtra(VoiceSessionService.EXTRA_STATE));
            if (eyes != null && !isAsleep())
                eyes.setMood(speaking ? EyePetView.Mood.THINKING : EyePetView.Mood.CALM);
            return;
        }
        if ("tool_call".equals(event)) {
            String callId = intent.getStringExtra(VoiceSessionService.EXTRA_CALL_ID);
            String name = intent.getStringExtra(VoiceSessionService.EXTRA_TOOL_NAME);
            String arguments = intent.getStringExtra(VoiceSessionService.EXTRA_ARGUMENTS);
            if (callId == null || name == null || arguments == null) return;
            try {
                toolCallExecutor.execute(() -> {
                    try {
                        String result = executeBellotaTool(name, new JSONObject(arguments), null, callId);
                        VoiceSessionService.sendToolResult(getApplicationContext(), callId, result, false);
                    } catch (Exception error) {
                        VoiceSessionService.sendToolResult(getApplicationContext(), callId,
                                error.getMessage() == null ? "No se pudo ejecutar la herramienta." : error.getMessage(), true);
                    }
                });
            } catch (RejectedExecutionException ignored) {
                VoiceSessionService.sendToolResult(getApplicationContext(), callId,
                        "Bellota está cerrando y no puede ejecutar esta acción.", true);
            }
        }
    }


    private String currentOnlineVoiceStatusText() {
        return formatOnlineVoiceStatus(lastOnlineVoiceState, lastOnlineVoiceProvider, lastOnlineVoiceDetail);
    }

    private String formatOnlineVoiceStatus(String state, String provider, String detail) {
        String motor = provider != null
                ? (provider.toLowerCase(Locale.ROOT).contains("gemini") ? "Gemini Live" : "OpenAI Realtime")
                : engineLabel(currentOnlineEngine());
        if (VoiceProvider.State.REQUESTING_CREDENTIAL.name().equals(state))
            return "Solicitando credencial segura de " + motor + "...";
        if (VoiceProvider.State.CONNECTING.name().equals(state))
            return "Conectando con " + motor + "...";
        if (VoiceProvider.State.CONNECTED.name().equals(state))
            return motor + " conectado. La voz online está activa.";
        if (VoiceProvider.State.RECONNECTING.name().equals(state))
            return detail == null || detail.trim().isEmpty()
                    ? "La conexión se interrumpió. Bellota está intentando recuperarla."
                    : detail;
        if (VoiceProvider.State.FALLBACK_LOCAL.name().equals(state))
            return detail == null || detail.trim().isEmpty()
                    ? "Los motores online no están disponibles. Bellota continúa con voz local."
                    : detail;
        if (VoiceProvider.State.CLOSED.name().equals(state))
            return detail == null || detail.trim().isEmpty() ? "La sesión online está cerrada." : detail;
        return detail == null || detail.trim().isEmpty()
                ? "Dispositivo vinculado. La conexión online todavía no está iniciada."
                : detail;
    }

    private void buildPetScreen() {
        FrameLayout root = new FrameLayout(this);
        petRoot = root;
        root.setBackgroundColor(0xFF080D10);
        eyes = new EyePetView(this);
        eyes.setLightTheme(false);
        eyes.setOnClickListener(v -> { }); // la reacción al toque se resuelve en ACTION_UP (onPetTouched)
        eyes.setOnTouchListener((view, event) -> {
            if (event.getPointerCount() > 1) {
                if (event.getActionMasked() == MotionEvent.ACTION_POINTER_DOWN && petMemory != null)
                    petMemory.remember("contacto_multiple", "Bellota recibió un toque con varios dedos.");
                return true;
            }
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                touchStartedAt = System.currentTimeMillis();
                touchStartX = event.getX();
                touchStartY = event.getY();
                touchPressure = event.getPressure();
                return true;
            }
            if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                long duration = System.currentTimeMillis() - touchStartedAt;
                float distance = (float) Math.hypot(event.getX() - touchStartX, event.getY() - touchStartY);
                if (duration >= android.view.ViewConfiguration.getLongPressTimeout()
                        && distance <= dp(24)) {
                    showDiagnosticsDialog();
                } else {
                    boolean stroke = distance > 24f || duration > 420L;
                    boolean firm = !stroke && touchPressure >= 0.72f && duration < 190L;
                    onPetTouched(firm ? "rough_touch" : "caress", firm);
                    view.performClick();
                }
                return true;
            }
            return true;
        });
        int width = (int)(getResources().getDisplayMetrics().widthPixels * 0.42f);
        int height = (int)(getResources().getDisplayMetrics().heightPixels * 0.34f);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(width, height);
        params.leftMargin = (getResources().getDisplayMetrics().widthPixels - width) / 2;
        params.topMargin = (getResources().getDisplayMetrics().heightPixels - height) / 2;
        root.addView(eyes, params);
        playfield = new PlayfieldView(this);
        playfield.setListener(new PlayfieldView.Listener() {
            @Override public void onAttention(float x, float y) { if (eyes != null) eyes.lookAtParentPoint(x, y); }
            @Override public void onEvent(PlayfieldView.Game game, String event) { handleGameEvent(game, event); }
            @Override public void onFinished(PlayfieldView.Game game) { finishGame(); }
        });
        root.addView(playfield, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // Acceso discreto a la vinculación online. No modifica ni interrumpe la voz local.
        android.widget.TextView aiButton = new android.widget.TextView(this);
        aiButton.setText("IA");
        aiButton.setTextColor(0xFFE8F3F2);
        aiButton.setTextSize(12f);
        aiButton.setGravity(android.view.Gravity.CENTER);
        aiButton.setBackground(makeAuthButtonBackground());
        aiButton.setPadding(dp(14), dp(8), dp(14), dp(8));
        FrameLayout.LayoutParams aiParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.TOP | android.view.Gravity.END);
        aiParams.topMargin = dp(12);
        aiParams.rightMargin = dp(12);
        root.addView(aiButton, aiParams);
        aiButton.setOnClickListener(v -> showOnlinePairingDialog());

        setContentView(root);
    }

    /**
     * Panel temporal de diagnóstico. Se abre manteniendo presionada a Bellota.
     * No muestra credenciales, tokens ni transcripciones.
     */
    private void showDiagnosticsDialog() {
        android.widget.TextView report = new android.widget.TextView(this);
        report.setTextColor(0xFFE7EEEE);
        report.setTextSize(12f);
        report.setTypeface(android.graphics.Typeface.MONOSPACE);
        report.setPadding(dp(16), dp(12), dp(16), dp(12));
        report.setText(buildDiagnosticsReport());

        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(report);

        android.widget.LinearLayout content = new android.widget.LinearLayout(this);
        content.setOrientation(android.widget.LinearLayout.VERTICAL);
        android.widget.LinearLayout actions = new android.widget.LinearLayout(this);
        actions.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        actions.setPadding(dp(8), dp(6), dp(8), dp(6));

        android.widget.Button copy = new android.widget.Button(this);
        copy.setText("Copiar");
        copy.setOnClickListener(v -> {
            android.content.ClipboardManager clipboard =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (clipboard != null) {
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText(
                        "Diagnóstico de Bellota", buildDiagnosticsReport()));
                Toast.makeText(this, "Informe copiado.", Toast.LENGTH_SHORT).show();
            }
        });
        android.widget.Button share = new android.widget.Button(this);
        share.setText("Compartir");
        share.setOnClickListener(v -> {
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(Intent.EXTRA_SUBJECT, "Informe de diagnóstico de Bellota");
            send.putExtra(Intent.EXTRA_TEXT, buildDiagnosticsReport());
            startActivity(Intent.createChooser(send, "Compartir diagnóstico"));
        });
        android.widget.Button clear = new android.widget.Button(this);
        clear.setText("Borrar historial");
        clear.setOnClickListener(v -> new android.app.AlertDialog.Builder(this)
                .setTitle("Borrar diagnóstico")
                .setMessage("Se eliminarán los eventos guardados en este teléfono.")
                .setNegativeButton("Cancelar", null)
                .setPositiveButton("Borrar", (d, which) -> {
                    DebugLog.clear();
                    report.setText(buildDiagnosticsReport());
                }).show());
        actions.addView(copy, new android.widget.LinearLayout.LayoutParams(0, -2, 1f));
        actions.addView(share, new android.widget.LinearLayout.LayoutParams(0, -2, 1f));
        actions.addView(clear, new android.widget.LinearLayout.LayoutParams(0, -2, 1f));
        content.addView(actions);
        content.addView(scroll, new android.widget.LinearLayout.LayoutParams(-1, dp(440)));

        android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(this)
                .setTitle("Diagnóstico completo de Bellota")
                .setView(content)
                .setPositiveButton("Actualizar", null)
                .setNegativeButton("Cerrar", null)
                .create();
        dialog.setOnShowListener(ignored -> dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> report.setText(buildDiagnosticsReport())));
        dialog.show();
    }

    private String buildDiagnosticsReport() {
        StringBuilder out = new StringBuilder();
        out.append("BELLOTA | DIAGNÓSTICO TEMPORAL\n");
        out.append("Fecha: ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())).append('\n');
        out.append("App: ").append(BuildConfig.VERSION_NAME).append(" (").append(BuildConfig.VERSION_CODE).append(")\n");
        out.append("Android: ").append(android.os.Build.VERSION.RELEASE)
                .append(" / API ").append(android.os.Build.VERSION.SDK_INT).append('\n');
        out.append("Dispositivo: ").append(android.os.Build.MANUFACTURER).append(' ')
                .append(android.os.Build.MODEL).append('\n');
        out.append("Micrófono: ").append(checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED ? "PERMITIDO" : "SIN PERMISO").append('\n');
        out.append("Internet: ");
        android.net.ConnectivityManager connectivity =
                (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        android.net.Network activeNetwork = connectivity == null ? null : connectivity.getActiveNetwork();
        android.net.NetworkCapabilities capabilities = connectivity == null || activeNetwork == null
                ? null : connectivity.getNetworkCapabilities(activeNetwork);
        boolean online = capabilities != null && (capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                || capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)
                || capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET));
        out.append(online ? "RED DISPONIBLE" : "SIN RED DETECTADA").append('\n');
        String backend = getString(R.string.backend_base_url).trim();
        out.append("Backend URL: ").append(backend.startsWith("https://") ? "CONFIGURADA (HTTPS)" : "NO CONFIGURADA").append('\n');
        SecureTokenStore tokenStore = new SecureTokenStore(getApplicationContext());
        out.append("Dispositivo vinculado localmente: ").append(tokenStore.hasAccessKey() ? "SÍ (credencial guardada)" : "NO").append('\n');
        out.append("Voz local TTS: ").append(localVoice == null ? "NO INICIALIZADA"
                : localVoice.isReady() ? "LISTA" : "NO LISTA").append('\n');
        out.append("Reconocimiento local: ").append(localRecognitionPaused ? "PAUSADO" : "NO PAUSADO").append('\n');
        out.append("Foreground reconocimiento local: ")
                .append(VoiceRecognitionService.isForegroundRunning() ? "EN EJECUCIÓN" : "DETENIDO").append('\n');
        out.append("Servicio voz online activo: ").append(VoiceSessionService.isActive(this) ? "SÍ" : "NO").append('\n');
        out.append("Foreground servicio online: ")
                .append(VoiceSessionService.isForegroundRunning() ? "EN EJECUCIÓN" : "DETENIDO").append('\n');
        out.append("Servicio online inicializado: ")
                .append(VoiceSessionService.isServiceRunning() ? "SÍ" : "NO").append('\n');
        out.append("Proceso: ").append(android.os.Process.myPid()).append('\n');
        out.append("App en modo debug: ").append(BuildConfig.DEBUG ? "SÍ" : "NO").append('\n');
        android.app.ActivityManager activityManager = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
        if (activityManager != null) {
            android.app.ActivityManager.MemoryInfo memoryInfo = new android.app.ActivityManager.MemoryInfo();
            activityManager.getMemoryInfo(memoryInfo);
            out.append("Memoria disponible: ").append(memoryInfo.availMem / (1024 * 1024)).append(" MB\n");
        }
        out.append("\n--- ESTADO DE CONEXIÓN ---\n");
        out.append("Transporte: ").append(capabilities == null ? "DESCONOCIDO"
                : capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ? "WIFI"
                : capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) ? "DATOS MÓVILES"
                : capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) ? "ETHERNET" : "OTRO").append('\n');
        out.append("Red validada por Android: ").append(capabilities != null && capabilities.hasCapability(
                android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) ? "SÍ" : "NO").append('\n');
        out.append("\n--- DIAGNÓSTICO DE MOTORES DE VOZ ---\n");
        out.append("[RECONOCIMIENTO LOCAL ANDROID]\n");
        out.append(com.bellota.mascota.voice.VoiceEngineDiagnostics.localEngineReport(this));
        out.append("Estado del motor local en esta sesión: ")
                .append(VoiceRecognitionService.isForegroundRunning() ? "SERVICIO ACTIVO" : "SERVICIO INACTIVO").append('\n');
        out.append("\n[RECONOCIMIENTO ONLINE]\n");
        out.append("Motor seleccionado: ").append(selectedOnlineEngine == null
                ? "NINGUNO" : engineLabel(selectedOnlineEngine)).append('\n');
        out.append("Último proveedor informado: ")
                .append(lastOnlineVoiceProvider == null ? "ninguno" : lastOnlineVoiceProvider).append('\n');
        out.append("Último estado: ").append(lastOnlineVoiceState == null ? "desconocido" : lastOnlineVoiceState).append('\n');
        out.append("Servicio online foreground: ")
                .append(VoiceSessionService.isForegroundRunning() ? "SÍ" : "NO").append('\n');
        if (lastOnlineVoiceDetail != null && !lastOnlineVoiceDetail.trim().isEmpty()) {
            out.append("Detalle último estado: ").append(DebugLog.sanitizeForReport(lastOnlineVoiceDetail)).append('\n');
        }
        out.append("\n--- HISTORIAL COMPLETO DE EVENTOS (máx. 700) ---\n");
        String logs = DebugLog.dump();
        out.append(logs.isEmpty() ? "No hay eventos registrados. Los próximos intentos quedarán registrados aquí.\n" : logs);
        out.append("\nPrivacidad: no se guardan audio ni transcripciones. Claves, tokens y valores sensibles se ocultan. El informe incluye estados, errores técnicos y datos del dispositivo.\n");
        return out.toString();
    }

    // ---------------------------------------------------------------------------
    // Rutina autónoma: sueño, escalera del aburrimiento y juegos
    // ---------------------------------------------------------------------------

    private boolean isAsleep() { return autonomy != null && autonomy.isSleeping(); }

    private boolean isForcedState() {
        return autonomy != null && (autonomy.isForcedSleep() || "forced".equals(pendingSleepReason));
    }

    private boolean isBusy() {
        return System.currentTimeMillis() < busyUntil || pendingSleepTask != null || hideSeekActive
                || (playfield != null && playfield.isRunning());
    }

    private ConversationMemory memory() { return conversationEngine == null ? null : conversationEngine.memory(); }

    private boolean containsWakeWord(String text) {
        return text != null && text.matches("(?s).*\\bbellota\\b.*");
    }

    private static String simplify(String spoken) {
        if (spoken == null) return "";
        return spoken.toLowerCase(new Locale("es", "AR"))
                .replace("á", "a").replace("é", "e").replace("í", "i").replace("ó", "o").replace("ú", "u").trim();
    }

    private void runAutonomousTick() {
        int hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY);
        boolean quiet = hour >= 0 && hour < 7;
        if (autonomy.isSleeping()) {
                AutonomousBehavior.Action sleepAction = autonomy.next(petLife, quiet);

            if (sleepAction == AutonomousBehavior.Action.WAKE_UP) wakeUp(false, true);
            return;
        }
        if (isBusy()) return;
        applyStageMood();
        boolean wasForcedSleep = autonomy.isForcedSleep();
        AutonomousBehavior.Action action = autonomy.next(petLife, quiet);

        if (action != AutonomousBehavior.Action.NONE && petMemory != null) petMemory.remember("actividad", action.name());
        runAction(action);
    }

    /** El ánimo de fondo acompaña la escalera: aburrida, fastidiada u ofendida. */
    private void applyStageMood() {
        int stage = autonomy.getStage(petLife);
        EyePetView.Mood mood = eyes.getMood();
        int irritation = autonomy.getTrait("irritation");
        if (irritation >= 65) {
            if (mood != EyePetView.Mood.OFFENDED) {
                eyes.setMood(EyePetView.Mood.OFFENDED);
                eyes.lookAway(rnd.nextBoolean() ? 1 : -1);
            }
        } else if (irritation >= 40) {
            if (mood != EyePetView.Mood.ANGRY && mood != EyePetView.Mood.OFFENDED)
                eyes.setMood(EyePetView.Mood.ANGRY);
        } else if (stage >= 5) {
            if (mood != EyePetView.Mood.OFFENDED) {
                eyes.setMood(EyePetView.Mood.OFFENDED);
                eyes.lookAway(rnd.nextBoolean() ? 1 : -1);
            }
        } else if (stage == 4) {
            if (mood != EyePetView.Mood.ANGRY && mood != EyePetView.Mood.OFFENDED) {
                eyes.setMood(rnd.nextInt(100) < 70 ? EyePetView.Mood.ANGRY : EyePetView.Mood.BORED);
            }
        } else if (stage >= 1 && stage <= 2) {
            if (mood != EyePetView.Mood.BORED && rnd.nextInt(100) < 50) eyes.setMood(EyePetView.Mood.BORED);
        } else if (stage == 0 && (mood == EyePetView.Mood.ANGRY || mood == EyePetView.Mood.OFFENDED
                || mood == EyePetView.Mood.BORED)) {
            eyes.setMood(EyePetView.Mood.CALM);
        }
    }

    private void runAction(AutonomousBehavior.Action action) {
        long now = System.currentTimeMillis();
        switch (action) {
            case REST_TIRED: startSleepSequence("tired"); break;
            case REST_BORED: startSleepSequence("bored"); break;
            case REST_NIGHT: startSleepSequence("night"); break;
            case REST_FORCED: startSleepSequence("forced"); break;
            case WAKE_UP: wakeUp(false, true); break;
            case THINK: eyes.setMood(EyePetView.Mood.THINKING); break;
            case LOOK_AROUND:
                if (autonomy.getStage(petLife) <= 3) eyes.performAutonomousBehavior();
                else eyes.lookDirection(rnd.nextFloat() * 0.6f - 0.3f, rnd.nextFloat() * 0.3f - 0.15f, 900L);
                if (rnd.nextInt(100) < 20) moveEyesAroundScreen();
                break;
            case YAWN:
                eyes.yawn();
                busyUntil = now + 3000L;
                if (rnd.nextInt(100) < 60) speakIfEnabled(lines.yawn());
                break;
            case MONOLOGUE:
                eyes.setMood(rnd.nextBoolean() ? EyePetView.Mood.THINKING : EyePetView.Mood.CURIOUS);
                speakIfEnabled(lines.monologue(memory()));
                busyUntil = now + 4000L;
                break;
            case INITIATE_CHAT:
                doInitiative();
                busyUntil = now + 5000L;
                break;
            case ANNOY:
                eyes.setMood(EyePetView.Mood.ANGRY);
                eyes.blinkNow();
                speakIfEnabled(lines.annoyed(memory()));
                busyUntil = now + 4000L;
                break;
            case TURN_AWAY:
                eyes.setMood(EyePetView.Mood.OFFENDED);
                eyes.lookAway(rnd.nextBoolean() ? 1 : -1);
                if (rnd.nextInt(100) < 70) speakIfEnabled(lines.sulk());
                busyUntil = now + 3000L;
                break;
            case GAME_DOT:
                eyes.playAutonomousGame();
                busyUntil = now + 4500L;
                applyPlayEffects();
                if (rnd.nextInt(100) < 40) speakIfEnabled(lines.game("dot"));
                break;
            case GAME_BALL: startGame(PlayfieldView.Game.BALL, "ball"); break;
            case GAME_BUBBLES: startGame(PlayfieldView.Game.BUBBLES, "bubbles"); break;
            case GAME_FLY: startGame(PlayfieldView.Game.FLY, "fly"); break;
            case GAME_STARS: startGame(PlayfieldView.Game.STARS, "stars"); break;
            case GAME_HIDE: startHideAndSeek(); break;
            default: break;
        }
    }

    private void applyPlayEffects() {
        if (petLife != null) petLife.setNeeds(Math.max(5, petLife.getEnergy() - 2), Math.min(100, petLife.getFun() + 8));
    }

    /** Charla por iniciativa propia: usa nombre, apodos y gustos. */
    private void doInitiative() {
        ConversationMemory m = memory();
        PetVoiceLines.Talk talk = lines.initiative(m, autonomy.getTrait("irritation"),
                autonomy.getTrait("affection"), false);
        if (autonomy.getTrait("irritation") < 40) eyes.setMood(EyePetView.Mood.HAPPY);
        else if (autonomy.getTrait("irritation") >= 65) eyes.setMood(EyePetView.Mood.OFFENDED);
        else eyes.setMood(EyePetView.Mood.ANGRY);
        if (talk.expect != null && m != null && soundEnabled && localVoice != null) {
            m.expect(talk.expect, System.currentTimeMillis());
        }
        speakIfEnabled(talk.text);
    }

    // ---- Juegos en la capa de juego ----------------------------------------------

    private void startGame(PlayfieldView.Game game, String key) {
        if (playfield == null || eyes == null) return;
        eyes.setMood(EyePetView.Mood.CURIOUS);
        playfield.setFocus(eyes.getX() + eyes.getWidth() / 2f, eyes.getY() + eyes.getHeight() / 2f);
        playfield.start(game);
        if (!playfield.isRunning()) return;
        busyUntil = System.currentTimeMillis() + 15000L;
        applyPlayEffects();
        if (rnd.nextInt(100) < 50) speakIfEnabled(lines.game(key));
    }

    private void handleGameEvent(PlayfieldView.Game game, String event) {
        if (eyes == null || event == null) return;
        switch (event) {
            case "ball_bounce":
                if (eyes.getMood() != EyePetView.Mood.HAPPY) eyes.setMood(EyePetView.Mood.HAPPY);
                eyes.blinkNow();
                break;
            case "bubble_pop":
                eyes.blinkNow();
                break;
            case "fly_close":
                eyes.setMood(EyePetView.Mood.ANGRY);
                handler.postDelayed(() -> {
                    if (eyes != null && playfield != null && playfield.currentGame() == PlayfieldView.Game.FLY
                            && eyes.getMood() == EyePetView.Mood.ANGRY) eyes.setMood(EyePetView.Mood.CURIOUS);
                }, 900L);
                if (rnd.nextInt(100) < 30) speakIfEnabled(lines.game("flyClose"));
                break;
            case "fly_caught":
                eyes.setMood(EyePetView.Mood.HAPPY);
                eyes.bounce();
                if (rnd.nextInt(100) < 70) speakIfEnabled(lines.game("flyCaught"));
                break;
            case "star":
                eyes.setMood(EyePetView.Mood.SURPRISED);
                handler.postDelayed(() -> {
                    if (eyes != null && playfield != null && playfield.currentGame() == PlayfieldView.Game.STARS
                            && eyes.getMood() == EyePetView.Mood.SURPRISED) eyes.setMood(EyePetView.Mood.CURIOUS);
                }, 700L);
                break;
            default: break;
        }
    }

    private void finishGame() {
        busyUntil = System.currentTimeMillis() + 1500L;
        if (eyes == null) return;
        eyes.lookDirection(0f, 0f, 500L);
        eyes.setMood(EyePetView.Mood.HAPPY);
    }

    // ---- Escondite: los ojos se esconden fuera de pantalla y se asoman ---------------

    private void startHideAndSeek() {
        if (petRoot == null || eyes == null || petRoot.getWidth() == 0 || eyes.getWidth() == 0) return;
        final int token = ++hideSeekToken;
        hideSeekActive = true;
        busyUntil = System.currentTimeMillis() + 20000L;
        applyPlayEffects();
        final float rw = petRoot.getWidth(), rh = petRoot.getHeight(), ew = eyes.getWidth(), eh = eyes.getHeight();
        final float cx = (rw - ew) / 2f, cy = (rh - eh) / 2f;
        final int side = rnd.nextInt(3); // 0 izquierda, 1 derecha, 2 abajo
        final float hx, hy, px, py, gx, gy;
        if (side == 0) { hx = -ew * 0.92f; hy = cy; px = -ew * 0.45f; py = cy; gx = 0.34f; gy = 0f; }
        else if (side == 1) { hx = rw - ew * 0.08f; hy = cy; px = rw - ew * 0.55f; py = cy; gx = -0.34f; gy = 0f; }
        else { hx = cx; hy = rh - eh * 0.08f; px = cx; py = rh - eh * 0.55f; gx = 0f; gy = -0.2f; }
        eyes.setMood(EyePetView.Mood.CURIOUS);
        if (rnd.nextInt(100) < 60) speakIfEnabled(lines.game("hide"));
        slideEyes(hx, hy, 900L);
        hideSeekStep(token, 2400L, () -> { slideEyes(px, py, 650L); eyes.lookDirection(gx, gy, 400L); });
        hideSeekStep(token, 3900L, () -> slideEyes(hx, hy, 600L));
        hideSeekStep(token, 5600L, () -> { slideEyes(px, py, 650L); eyes.lookDirection(gx, gy, 400L); });
        hideSeekStep(token, 6900L, () -> {
            slideEyes(cx, cy, 450L);
            eyes.lookDirection(0f, 0f, 300L);
            eyes.setMood(EyePetView.Mood.SURPRISED);
            if (rnd.nextInt(100) < 70) speakIfEnabled(lines.game("peek"));
        });
        hideSeekStep(token, 7600L, () -> { eyes.setMood(EyePetView.Mood.HAPPY); eyes.bounce(); });
        hideSeekStep(token, 9200L, () -> { hideSeekActive = false; busyUntil = System.currentTimeMillis() + 1000L; });
    }

    private void hideSeekStep(final int token, long delayMs, final Runnable step) {
        handler.postDelayed(() -> { if (token == hideSeekToken && hideSeekActive && eyes != null) step.run(); }, delayMs);
    }

    private void slideEyes(float x, float y, long durationMs) {
        eyes.animate().cancel();
        eyes.animate().x(x).y(y).setDuration(durationMs)
                .setInterpolator(new android.view.animation.AccelerateDecelerateInterpolator()).start();
    }

    /** Corta juegos y escondite en curso (por ejemplo, porque el usuario le habló). */
    private void cancelActivities() {
        if (playfield != null) playfield.stop(false);
        if (hideSeekActive) {
            hideSeekActive = false;
            hideSeekToken++;
            if (petRoot != null && eyes != null && petRoot.getWidth() > 0) {
                eyes.animate().cancel();
                eyes.animate().x((petRoot.getWidth() - eyes.getWidth()) / 2f)
                        .y((petRoot.getHeight() - eyes.getHeight()) / 2f).setDuration(350L).start();
            }
        }
        busyUntil = 0L;
    }

    // ---- Sueño ----------------------------------------------------------------------

    /** Avisa que se va a dormir; da unos segundos para decirle "no te duermas". */
    private void startSleepSequence(final String reason) {
        if (autonomy == null || eyes == null || autonomy.isSleeping() || pendingSleepTask != null) return;
        cancelActivities();
        ConversationMemory m = memory();
        String phrase;
        switch (reason) {
            case "bored": phrase = lines.boredSleep(m); break;
            case "night": phrase = lines.nightSleep(m); break;
            case "forced": phrase = lines.forcedSleep(); break;
            case "asked": phrase = lines.askedSleep(m); break;
            default: phrase = lines.tiredSleep(m); break;
        }
        final boolean forced = "forced".equals(reason);
        eyes.setMood(EyePetView.Mood.SLEEPY);
        speakIfEnabled(phrase);
        busyUntil = System.currentTimeMillis() + (forced ? 5000L : 10000L);
        pendingSleepReason = reason;
        pendingSleepTask = () -> { pendingSleepTask = null; pendingSleepReason = null; beginSleep(reason); };
        handler.postDelayed(pendingSleepTask, forced ? 3500L : 8000L);
    }

    private void beginSleep(String reason) {
        if (autonomy == null || eyes == null) return;
        autonomy.startSleep(reason);
        eyes.setMood(EyePetView.Mood.SLEEPING);
        dimScreen(true);

        if (petMemory != null) petMemory.remember("sueno", "Bellota se fue a dormir (" + reason + ").");
    }

    /** Cancela el aviso de sueño si todavía no se durmió (salvo sueño obligatorio). */
    private boolean cancelPendingSleep() {
        if (pendingSleepTask == null || "forced".equals(pendingSleepReason)) return false;
        handler.removeCallbacks(pendingSleepTask);
        pendingSleepTask = null;
        pendingSleepReason = null;
        busyUntil = 0L;
        if (eyes != null) eyes.setMood(EyePetView.Mood.HAPPY);
        return true;
    }

    private void wakeUp(boolean manual, boolean speak) {
        if (autonomy == null || eyes == null) return;
        autonomy.wake(manual);
        dimScreen(false);

        eyes.setMood(manual ? EyePetView.Mood.SURPRISED : EyePetView.Mood.HAPPY);
        if (manual) {
            handler.postDelayed(() -> {
                if (!isAsleep() && eyes != null && eyes.getMood() == EyePetView.Mood.SURPRISED) eyes.setMood(EyePetView.Mood.HAPPY);
            }, 900L);
        }
        eyes.blinkNow();
        if (speak) speakIfEnabled(lines.wake(manual, memory()));
        if (petMemory != null) petMemory.remember("sueno", manual ? "La despertaron." : "Bellota despertó descansada.");
    }

    private void mumbleInSleep() {
        long now = System.currentTimeMillis();
        if (now - lastMumbleAt < 6000L) return;
        lastMumbleAt = now;
        speakIfEnabled(lines.mumble());
    }

    private void dimScreen(boolean dim) {
        WindowManager.LayoutParams attributes = getWindow().getAttributes();
        attributes.screenBrightness = dim ? 0.03f : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        getWindow().setAttributes(attributes);
    }

    /** Restablece pantalla y ojos según el estado guardado (al abrir o volver a la app). */
    private void applySleepVisuals() {
        if (eyes == null || autonomy == null) return;
        boolean asleep = autonomy.isSleeping();
        dimScreen(asleep);
        if (asleep) eyes.setMood(EyePetView.Mood.SLEEPING);

    }

    // ---- Interacción con el usuario ---------------------------------------------------

    private void onPetTouched(String kind, boolean firm) {
        if (isForcedState()) { // ya no puede mantenerse despierta
            if (petMemory != null) petMemory.remember(kind, "Tocaron a Bellota cuando ya no podía mantenerse despierta.");
            mumbleInSleep();
            return;
        }
        if (cancelPendingSleep() && petMemory != null) petMemory.remember("sueno", "El usuario la tocó y no se durmió.");
        userInteracted(kind, true);
        if (petMemory != null) petMemory.remember(kind,
                firm ? "Toque breve y firme; Bellota lo interpretó como un golpe."
                        : "Contacto prolongado o suave; Bellota lo interpretó como una caricia.");
        if (eyes != null && !isAsleep()) {
            if (firm) eyes.setMood(EyePetView.Mood.SURPRISED);
            else eyes.reactToAttention();
        }
    }

    /** Distingue cariño y disculpas de una interacción cotidiana para ajustar el ánimo. */
    private String classifyEmotionalInteraction(String text) {
        if (text == null) return "attention";
        String value = simplify(text);
        if (value.contains("perdon") || value.contains("lo siento") || value.contains("disculpa")
                || value.contains("no quise") || value.contains("no era mi intencion")
                || value.contains("tenes razon") || value.contains("tienes razon")) return "apology";
        if (value.contains("te quiero") || value.contains("te amo") || value.contains("te adoro")
                || value.contains("te aprecio") || value.contains("sos hermosa") || value.contains("sos linda")
                || value.contains("sos bella") || value.contains("preciosa") || value.contains("mi vida")
                || value.contains("corazon") || value.contains("hermosa bellota") || value.contains("linda bellota"))
            return "affectionate";
        return "attention";
    }

    /** Registra la interacción, despierta si dormía, corta juegos y celebra si estaba fastidiada. */
    private void userInteracted(String kind, boolean speak) {
        if (autonomy == null) return;
        boolean wasSleeping = autonomy.isSleeping();
        autonomy.onInteraction(petLife, kind);
        if (wasSleeping) wakeUp(true, speak);
        cancelActivities();
        busyUntil = System.currentTimeMillis() + 5000L; // un respiro antes de que vuelva a hacer cosas sola
        int reconcile = autonomy.takeReconcileStage();
        if (reconcile >= 4 && !wasSleeping && eyes != null) {
            eyes.lookDirection(0f, 0f, 400L);
            eyes.setMood(EyePetView.Mood.HAPPY);
            eyes.bounce();
            if (speak) speakIfEnabled(lines.reconcile(reconcile, memory()));
        }
    }

    /** "No te duermas", "dormite", "despertate". Devuelve true si el texto era uno de esos comandos. */
    private boolean handleCompanionCommand(String text, boolean speak) {
        if (autonomy == null || text == null || text.isEmpty()) return false;
        Utterance utterance = Utterance.of(text);
        if (utterance.hasPhrase("no te duermas") || utterance.hasPhrase("no te vayas a dormir")
                || utterance.hasPhrase("no te vayas a descansar") || utterance.hasPhrase("quedate despierta")) {
            onStayAwake(speak);
            return true;
        }
        boolean sleepRequest = utterance.text.equals("dormite")
                || utterance.startsWith("anda a dormir") || utterance.startsWith("andate a dormir")
                || utterance.startsWith("anda a descansar") || utterance.startsWith("por favor dormite");
        if (sleepRequest) {
            if (!autonomy.isSleeping() && pendingSleepTask == null) {
                autonomy.setStayAwake(false);
                startSleepSequence("asked");
            }
            return true;
        }
        boolean wakeRequest = utterance.text.equals("despertate") || utterance.text.equals("levantate")
                || utterance.text.equals("desperta") || utterance.startsWith("despertate bellota")
                || utterance.startsWith("levantate bellota");
        if (wakeRequest && autonomy.isSleeping() && !autonomy.isForcedSleep()) {
            wakeUp(true, speak);
            return true;
        }
        return false;
    }

    private void onStayAwake(boolean speak) {
        if (isForcedState()) { // con 5% de energía el sueño es obligatorio
            if (speak) speakIfEnabled(lines.cantStayAwake());
            return;
        }
        autonomy.setStayAwake(true); // sigue haciendo compañía hasta quedarse sin energía
        boolean wasSleeping = autonomy.isSleeping();
        cancelPendingSleep();
        if (wasSleeping) wakeUp(true, false);
        if (eyes != null) eyes.setMood(EyePetView.Mood.HAPPY);
        if (speak) speakIfEnabled(lines.stayAwake(memory()));
        if (petMemory != null) petMemory.remember("sueno", "El usuario le pidió que no se duerma.");
    }

    private void moveEyesAroundScreen() {
        if (petRoot == null || eyes == null || petRoot.getWidth() == 0 || petRoot.getHeight() == 0) return;
        float maxX = Math.max(0, petRoot.getWidth() - eyes.getWidth());
        float maxY = Math.max(0, petRoot.getHeight() - eyes.getHeight());
        float targetX = (float)(Math.random() * maxX);
        float targetY = (float)(Math.random() * maxY);
        eyes.animate().cancel();
        eyes.animate().x(targetX).y(targetY).setDuration(1300L + (long)(Math.random() * 1700L))
                .setInterpolator(new android.view.animation.AccelerateDecelerateInterpolator()).start();
    }

    private void enterImmersiveMode() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN |
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    private void requestMicrophonePermission() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startVoiceCommands();
        else requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, MICROPHONE_PERMISSION);
    }

    private void registerVoiceReceiver() {
        if (voiceReceiverRegistered) return;
        IntentFilter filter = new IntentFilter();
        filter.addAction(VoiceRecognitionService.ACTION_RECOGNIZED);
        filter.addAction(VoiceRecognitionService.ACTION_STATUS);
        filter.addAction(VoiceRecognitionService.ACTION_STOPPED);
        filter.addAction(VoiceSessionService.ACTION_EVENT);
        if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(voiceEventsReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(voiceEventsReceiver, filter);
        voiceReceiverRegistered = true;
    }

    private void handleVoiceStatus(String status) {
        if (status == null || status.trim().isEmpty()) return;
        DebugLog.i("BellotaVoiceStatus", status);
        if (status.startsWith("Error de reconocimiento:")
                || status.startsWith("No hay un servicio de reconocimiento")
                || status.startsWith("No hay un reconocedor de voz local")
                || status.startsWith("No hay un motor de reconocimiento on-device")
                || status.startsWith("No hay un modelo español local")) {
            long now = System.currentTimeMillis();
            if (!paused && now - lastVoiceDiagnosticToastAt >= 10000L) {
                lastVoiceDiagnosticToastAt = now;
                Toast.makeText(this, status, Toast.LENGTH_LONG).show();
            }
        }
    }

    private void pauseLocalRecognition() {
        if (localRecognitionPaused || checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return;
        localRecognitionPaused = true;
        VoiceRecognitionService.pause(this);
    }

    private void resumeLocalRecognition() {
        if (onlineVoiceConnecting || VoiceSessionService.isActive(this)
                || checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return;
        if (!localRecognitionPaused) return;
        localRecognitionPaused = false;
        VoiceRecognitionService.resume(this);
    }

    private void startVoiceCommands() {
        if (onlineVoiceConnecting || VoiceSessionService.isActive(this)) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startLocalRecognizer();
    }

    private void startLocalRecognizer() {
        if (isFinishing() || onlineVoiceConnecting || VoiceSessionService.isActive(this)
                || checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return;
        localRecognitionPaused = false;
        VoiceRecognitionService.start(this);
    }

    private void handleVoiceCommand(String spoken) {
        handleVoiceCommand(spoken, false);
    }

    private void handleVoiceCommand(String spoken, boolean interactionAlreadyRecorded) {
        if (spoken == null || spoken.trim().isEmpty()) return;
        DebugLog.i("BellotaCommand", "Transcripción recibida; longitud=" + spoken.trim().length() + "; se procesa comando.");
        Utterance utterance = Utterance.of(spoken);
        String text = utterance.text;
        // El sueño obligatorio solo termina al recuperar la energía mínima.
        if (isForcedState()) return;
        // En sueño normal, la palabra de activación se exige también en reconocimiento local.
        // Se usa el mismo detector de palabra completa que en el reconocimiento local.
        if (isAsleep() && !containsWakeWord(text)) return;
        if (petMemory != null) petMemory.remember("voz_usuario", spoken);
        if (handleCompanionCommand(text, true)) return;
        if (VoiceCommandIntent.isMuteRequest(utterance)) {
            soundEnabled = false;
            if (localVoice != null) localVoice.stop();
            if (eyes != null) eyes.setMood(EyePetView.Mood.CALM);
            return;
        }
        if (VoiceCommandIntent.isUnmuteRequest(utterance)) {
            soundEnabled = true;
            speakIfEnabled("Ya puedo hablar otra vez.");
            return;
        }
        if (autonomy != null && autonomy.isForcedSleep()) { mumbleInSleep(); return; }
        if (!interactionAlreadyRecorded) {
            String interactionKind = classifyEmotionalInteraction(text);
            userInteracted(interactionKind, true);
        }
        if (eyes != null && !isAsleep()) eyes.reactToAttention();
        if (VoiceCommandIntent.isBatteryQuery(utterance)) {
            BatteryManager battery = (BatteryManager) getSystemService(BATTERY_SERVICE);
            int level = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
            speakIfEnabled(level >= 0 ? "El teléfono tiene " + level + " por ciento de batería."
                    : "No pude consultar la batería.");
            return;
        }
        if (VoiceCommandIntent.isTimeOrDateQuery(utterance)) {
            Date now = new Date();
            speakIfEnabled("Son las " + new SimpleDateFormat("HH:mm", new Locale("es", "AR")).format(now)
                    + ". Hoy es " + new SimpleDateFormat("EEEE d 'de' MMMM 'de' yyyy", new Locale("es", "AR")).format(now) + ".");
            return;
        }
        if (VoiceCommandIntent.isVolumeChangeRequest(utterance)) {
            AudioManager audio = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (audio == null) { speakIfEnabled("No pude acceder al volumen del teléfono."); return; }
            int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int current = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
            int requested = VoiceCommandIntent.requestedVolumePercent(utterance);
            int target = requested >= 0 ? Math.round(max * requested / 100f)
                    : Math.max(0, Math.min(max, current + (VoiceCommandIntent.volumeChangeDelta(utterance) * max / 100)));
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0);
            int actual = max <= 0 ? 0 : Math.round(audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f / max);
            if (petMemory != null) petMemory.remember("volumen_dispositivo", actual + "%");
            speakIfEnabled("Ajusté el volumen multimedia al " + actual + " por ciento.");
            return;
        }
        if (VoiceCommandIntent.isVolumeQuery(utterance)) {
            AudioManager audio = (AudioManager) getSystemService(AUDIO_SERVICE);
            speakIfEnabled("El volumen multimedia está al "
                    + Math.round(audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f
                    / audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)) + " por ciento.");
            return;
        }

        String mood = eyes == null ? "NEUTRAL" : eyes.getMood().name();
        Reply result = conversationEngine == null
                ? Reply.text(offlineReplies.reply(text, petLife, mood))
                : conversationEngine.respond(spoken, petLife, mood);
        if (result.type == Reply.Type.NEEDS_WEATHER) {
            requestWeather();
            return;
        }
        if (result.type == Reply.Type.TEXT && result.text != null) {
            speakIfEnabled(result.text);
        }
    }

    private JSONArray buildBellotaTools() throws org.json.JSONException {
        return BellotaToolCatalog.definitions();
    }

    private boolean isCurrentToolCall(VoiceProviderManager manager, String callId) {
        return manager != null ? manager.isToolCallCurrent(callId)
                : VoiceSessionService.isToolCallCurrent(this, callId);
    }

    private String executeBellotaTool(String name, JSONObject arguments,
                                      VoiceProviderManager manager, String callId) throws Exception {
        if (!isCurrentToolCall(manager, callId))
            throw new Exception("La solicitud pertenece a una sesión que ya terminó.");
        if ("get_weather".equals(name)) return executeWeatherTool(manager, callId);
        if (Looper.myLooper() == Looper.getMainLooper())
            return executeBellotaToolOnMainThread(name, arguments);
        AtomicReference<String> result = new AtomicReference<>();
        AtomicReference<Exception> failure = new AtomicReference<>();
        CountDownLatch completed = new CountDownLatch(1);
        handler.post(() -> {
            try {
                if (!isCurrentToolCall(manager, callId))
                    throw new Exception("La solicitud venció antes de ejecutar la acción.");
                result.set(executeBellotaToolOnMainThread(name, arguments));
            } catch (Exception e) { failure.set(e); }
            finally { completed.countDown(); }
        });
        if (!completed.await(6, TimeUnit.SECONDS)) throw new Exception("Bellota tardó demasiado en responder.");
        if (failure.get() != null) throw failure.get();
        return result.get();
    }

    private String executeWeatherTool(VoiceProviderManager manager, String callId) throws Exception {
        if (!isCurrentToolCall(manager, callId))
            throw new Exception("La solicitud pertenece a una sesión que ya terminó.");
        CountDownLatch completed = new CountDownLatch(1);
        AtomicReference<String> response = new AtomicReference<>();
        handler.post(() -> { if (eyes != null) eyes.setMood(EyePetView.Mood.THINKING); });
        WeatherService.fetch(getApplicationContext(), value -> {
            if (eyes != null) eyes.setMood(EyePetView.Mood.HAPPY);
            if (petMemory != null) petMemory.remember("consulta_clima", value);
            response.set(value);
            completed.countDown();
        });
        if (!completed.await(22000L, TimeUnit.MILLISECONDS)) {
            handler.post(() -> { if (eyes != null) eyes.setMood(EyePetView.Mood.CALM); });
            throw new Exception("La consulta del clima tardó demasiado. Podés volver a intentarlo.");
        }
        if (!isCurrentToolCall(manager, callId))
            throw new Exception("La sesión terminó antes de completar la consulta del clima.");
        return response.get() == null ? "No pude obtener el clima en este momento." : response.get();
    }

    private String executeBellotaToolOnMainThread(String name, JSONObject args) throws Exception {
        if ("get_battery_status".equals(name)) {
            BatteryManager battery = (BatteryManager) getSystemService(BATTERY_SERVICE);
            int level = battery == null ? -1 : battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
            return level >= 0 ? "La batería del dispositivo está al " + level + " por ciento."
                    : "Android no informó el nivel de batería.";
        }
        if ("get_device_volume".equals(name)) {
            AudioManager audio = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (audio == null) throw new Exception("El control de audio no está disponible.");
            int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int current = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
            return "El volumen multimedia está al " + (max <= 0 ? 0 : Math.round(current * 100f / max)) + " por ciento.";
        }
        if ("set_device_volume".equals(name)) {
            AudioManager audio = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (audio == null) throw new Exception("El control de audio no está disponible.");
            if (!args.has("percent") || args.isNull("percent")) throw new Exception("Falta el porcentaje de volumen.");
            int percent = args.getInt("percent");
            if (percent < 0 || percent > 100) throw new Exception("El volumen debe estar entre 0 y 100 por ciento.");
            int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int target = Math.round(max * percent / 100f);
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0);
            int actual = max <= 0 ? 0 : Math.round(audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f / max);
            if (petMemory != null) petMemory.remember("volumen_dispositivo", actual + "%");
            return "Volumen multimedia ajustado al " + actual + " por ciento.";
        }
        if ("get_current_datetime".equals(name)) {
            Date now = new Date();
            return "Son las " + new SimpleDateFormat("HH:mm", new Locale("es", "AR")).format(now)
                    + ". Hoy es " + new SimpleDateFormat("EEEE d 'de' MMMM 'de' yyyy", new Locale("es", "AR")).format(now) + ".";
        }
        if ("get_bellota_status".equals(name)) {
            String mood = eyes == null ? "unknown" : eyes.getMood().name().toLowerCase(Locale.ROOT);
            return "Estado: " + (isAsleep() ? "durmiendo" : "despierta")
                    + "; ánimo: " + mood
                    + "; energía: " + (petLife == null ? "?" : petLife.getEnergy())
                    + "; diversión: " + (petLife == null ? "?" : petLife.getFun())
                    + "; fastidio: " + (autonomy == null ? "?" : autonomy.getTrait("irritation")) + ".";
        }
        if ("set_bellota_emotion".equals(name)) {
            String emotion = args.optString("emotion", "").trim().toUpperCase(Locale.ROOT);
            if (isAsleep() || eyes == null) return "No puedo cambiar mi expresión mientras estoy dormida.";
            try { eyes.setMood(EyePetView.Mood.valueOf(emotion)); }
            catch (IllegalArgumentException e) { throw new Exception("Emoción no admitida."); }
            if (petMemory != null) petMemory.remember("animo_bellota", emotion.toLowerCase(Locale.ROOT));
            return "Mi expresión ahora es " + emotion.toLowerCase(Locale.ROOT) + ".";
        }
        if ("speak_as_bellota".equals(name)) {
            String phrase = args.optString("text", "").trim();
            if (phrase.isEmpty() || phrase.length() > 240) throw new Exception("La frase debe tener entre 1 y 240 caracteres.");
            if (isForcedState() || isAsleep()) return "No puedo hablar ahora: estoy durmiendo.";
            if (!soundEnabled) return "La voz está desactivada.";
            if (VoiceSessionService.isActive(this))
                return "Decí en voz alta exactamente esta frase, sin agregar comentarios: " + phrase;
            if (localVoice == null || !localVoice.isReady()) return "La voz local todavía no está lista.";
            speakIfEnabled(phrase);
            return "Estoy diciendo la frase.";
        }
        if ("interact_with_bellota".equals(name)) {
            if (isForcedState()) return "Estoy en descanso obligatorio y no puedo despertarme todavía.";
            String kind = args.optString("kind", "attention");
            if (!"attention".equals(kind) && !"caress".equals(kind)
                    && !"affectionate".equals(kind) && !"apology".equals(kind))
                throw new Exception("Tipo de interacción no admitido.");
            userInteracted(kind, false);
            if (petMemory != null) petMemory.remember("interaccion", kind);
            if (eyes != null && !isAsleep()) eyes.reactToAttention();
            return "Interacción registrada: " + kind + ".";
        }
        if ("play_with_bellota".equals(name)) {
            if (isAsleep() || isBusy()) return "Ahora no puedo empezar un juego.";
            String game = args.optString("game", "");
            PlayfieldView.Game selected;
            String key = game;
            switch (game) {
                case "ball": selected = PlayfieldView.Game.BALL; break;
                case "bubbles": selected = PlayfieldView.Game.BUBBLES; break;
                case "fly": selected = PlayfieldView.Game.FLY; break;
                case "stars": selected = PlayfieldView.Game.STARS; break;
                default: throw new Exception("Juego no admitido.");
            }
            startGame(selected, key);
            boolean startedGame = playfield != null && playfield.isRunning();
            if (startedGame && petMemory != null) petMemory.remember("juego", game);
            return startedGame ? "Empecé a jugar: " + game + "." : "No pude iniciar el juego.";
        }
        throw new Exception("Herramienta desconocida: " + name);
    }

    private void setupAmbientTheme(){ sensorManager=(SensorManager)getSystemService(SENSOR_SERVICE); if(sensorManager!=null){ lightSensor=sensorManager.getDefaultSensor(Sensor.TYPE_LIGHT); if(lightSensor!=null)sensorManager.registerListener(this,lightSensor,SensorManager.SENSOR_DELAY_NORMAL); } }
    @Override public void onSensorChanged(SensorEvent event){ if(event.sensor.getType()!=Sensor.TYPE_LIGHT||petRoot==null)return; long now=System.currentTimeMillis(); if(now-lastThemeChange<15000L)return; float lux=event.values[0]; boolean next=lightTheme?lux<85f:lux<25f; if(next!=lightTheme){lightTheme=next;lastThemeChange=now;petRoot.setBackgroundColor(lightTheme?0xFFF2F5F3:0xFF080D10);if(eyes!=null)eyes.setLightTheme(lightTheme);} }
    @Override public void onAccuracyChanged(Sensor sensor,int accuracy){}

    private void requestWeather() {
        if (weatherRequestPending) return;
        if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
                checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            waitingForWeatherPermission = true;
            requestPermissions(new String[]{Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION}, LOCATION_PERMISSION);
            return;
        }
        weatherRequestPending = true;
        if (eyes != null) eyes.setMood(EyePetView.Mood.THINKING);
        WeatherService.fetch(this, response -> {
            weatherRequestPending = false;
            if (isFinishing() || isDestroyed()) return;
            if (eyes != null) eyes.setMood(EyePetView.Mood.HAPPY);
            if (petMemory != null) petMemory.remember("consulta_clima", response);
            speakIfEnabled(response);
        });
    }

    private void speakIfEnabled(String text) {
        if (!soundEnabled || text == null || text.isEmpty()) return;
        // Mientras Realtime está activo, no mezclar la salida TTS local con el audio remoto.
        if (VoiceSessionService.isActive(this)) return;
        if (localVoice == null) return;
        if (petMemory != null) petMemory.remember("voz_bellota", text);
        pauseLocalRecognition();
        localVoice.speak(text);
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == MICROPHONE_PERMISSION) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startVoiceCommands();
            else Toast.makeText(this, "Bellota necesita permiso de micrófono para escucharte.", Toast.LENGTH_LONG).show();
        } else if (requestCode == LOCATION_PERMISSION && waitingForWeatherPermission) {
            waitingForWeatherPermission = false;
            if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                    checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) requestWeather();
            else speakIfEnabled("Para decirte el clima necesito permiso para consultar la ubicación del teléfono.");
        }
    }

    @Override protected void onResume() {
        super.onResume();
        paused = false;
        handler.removeCallbacks(autonomousRoutine);
        handler.postDelayed(autonomousRoutine, 1800L);
        handler.removeCallbacks(performanceSampler);
        handler.post(performanceSampler);
        enterImmersiveMode();
        applySleepVisuals();
        if(sensorManager!=null&&lightSensor!=null)sensorManager.registerListener(this,lightSensor,SensorManager.SENSOR_DELAY_NORMAL);
        VoiceSessionService.restoreIfActive(this);
        startVoiceCommands();
        if (eyes != null) eyes.resumeAnimation();
    }

    @Override protected void onPause() {
        paused = true;
        handler.removeCallbacks(autonomousRoutine);
        handler.removeCallbacks(performanceSampler);

        if (localVoice != null) localVoice.stop();

        cancelActivities();

        if (localRecognitionPaused && !onlineVoiceConnecting
                && !VoiceSessionService.isActive(this)
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            localRecognitionPaused = false;
            VoiceRecognitionService.resume(this);
        }

        if (eyes != null) eyes.pauseAnimation();
        if(sensorManager!=null)sensorManager.unregisterListener(this);
        super.onPause();
    }

    @Override protected void onDestroy() {

        toolCallExecutor.shutdownNow();
        VoiceRecognitionService.stop(this);
        handler.removeCallbacksAndMessages(null);
        if (voiceReceiverRegistered) {
            unregisterReceiver(voiceEventsReceiver);
            voiceReceiverRegistered = false;
        }

        

        if (localVoice != null) { localVoice.stop(); localVoice.release(); localVoice = null; }

        super.onDestroy();
    }
}
