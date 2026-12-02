package com.bellota.mascota.voice;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.IBinder;


/**
 * Mantiene el reconocimiento local mientras la interfaz está en segundo plano.
 * El micrófono queda indicado por una notificación persistente con acción Detener.
 */
public class VoiceRecognitionService extends Service {
    public static final String ACTION_START = "com.bellota.mascota.voice.START";
    public static final String ACTION_STOP = "com.bellota.mascota.voice.STOP";
    public static final String ACTION_PAUSE = "com.bellota.mascota.voice.PAUSE";
    public static final String ACTION_RESUME = "com.bellota.mascota.voice.RESUME";
    public static final String ACTION_RECOGNIZED = "com.bellota.mascota.voice.RECOGNIZED";
    public static final String ACTION_STATUS = "com.bellota.mascota.voice.STATUS";
    public static final String ACTION_STOPPED = "com.bellota.mascota.voice.STOPPED";
    public static final String EXTRA_TEXT = "text";
    private static final String CHANNEL_ID = "bellota_microphone";
    private static final int NOTIFICATION_ID = 2401;

    private ContinuousVoiceCommands recognizer;
    private static volatile boolean startRequested;
    private static volatile boolean foregroundRunning;
    private boolean foregroundStarted;
    private boolean paused;

    public static void start(Context context) {
        startServiceAction(context, ACTION_START);
    }

    public static void pause(Context context) {
        startServiceAction(context, ACTION_PAUSE);
    }

    public static void resume(Context context) {
        startServiceAction(context, ACTION_RESUME);
    }

    public static boolean isForegroundRunning() {
        return foregroundRunning;
    }

    public static void stop(Context context) {
        if (!startRequested) return;
        // Queue STOP behind a pending start instead of cancelling that start.
        // A plain stopService() can cancel startForegroundService() before
        // onStartCommand() promotes the service, crashing Android 8+.
        Intent intent = new Intent(context, VoiceRecognitionService.class);
        intent.setAction(ACTION_STOP);
        context.startService(intent);
    }

    private static void startServiceAction(Context context, String action) {
        Intent intent = new Intent(context, VoiceRecognitionService.class);
        intent.setAction(action);
        boolean wasRequested = startRequested;
        startRequested = true;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
        } catch (RuntimeException startError) {
            startRequested = wasRequested;
            com.bellota.mascota.core.DebugLog.initialize(context.getApplicationContext());
            com.bellota.mascota.core.DebugLog.e("BellotaRecognitionService",
                    "Android rechazó la orden de servicio " + action + ".", startError);
            throw startError;
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        com.bellota.mascota.core.DebugLog.initialize(getApplicationContext());
        foregroundRunning = false;
        com.bellota.mascota.core.DebugLog.i("BellotaRecognitionService", "Servicio de reconocimiento creado.");
        startRequested = true;
        createNotificationChannel();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        // Promote every command before branching: STOP and pause actions may also be
        // delivered to a service originally launched with startForegroundService().
        ensureForeground();
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            Intent stopped = new Intent(ACTION_STOPPED);
            stopped.setPackage(getPackageName());
            sendBroadcast(stopped);
            stopRecognition();
            stopForeground(true);
            foregroundStarted = false;
            foregroundRunning = false;
            stopSelf();
            return START_NOT_STICKY;
        }

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            sendStatus("Reconocimiento detenido: Android no concedió permiso de micrófono.");
            stopRecognition();
            stopForeground(true);
            foregroundStarted = false;
            foregroundRunning = false;
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_PAUSE.equals(action)) {
            paused = true;
            stopRecognition();
            updateNotification();
        } else if (ACTION_RESUME.equals(action)) {
            paused = false;
            updateNotification();
            startRecognition();
        } else {
            paused = false;
            updateNotification();
            startRecognition();
        }
        // El micrófono no se reactiva automáticamente después de una muerte del proceso
        // o un reinicio del teléfono. El usuario vuelve a abrir Bellota para reanudarlo.
        return START_NOT_STICKY;
    }

    private void sendStatus(String value) {
        com.bellota.mascota.core.DebugLog.i("BellotaRecognitionService", "Estado: " + value);
        Intent event = new Intent(ACTION_STATUS);
        event.setPackage(getPackageName());
        event.putExtra(EXTRA_TEXT, value);
        sendBroadcast(event);
    }

    private void ensureForeground() {
        if (foregroundStarted) return;
        try {
            startForeground(NOTIFICATION_ID, buildNotification());
            foregroundStarted = true;
            foregroundRunning = true;
            com.bellota.mascota.core.DebugLog.i("BellotaRecognitionService",
                    "Foreground de reconocimiento iniciado correctamente.");
        } catch (RuntimeException error) {
            foregroundStarted = false;
            foregroundRunning = false;
            com.bellota.mascota.core.DebugLog.e("BellotaRecognitionService",
                    "Android no permitió iniciar el foreground de reconocimiento.", error);
            throw error;
        }
    }

    private Notification buildNotification() {
        Intent stopIntent = new Intent(this, VoiceRecognitionService.class);
        stopIntent.setAction(ACTION_STOP);
        int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) pendingFlags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent stopPendingIntent = PendingIntent.getService(this, 0, stopIntent, pendingFlags);

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        builder.setSmallIcon(android.R.drawable.ic_btn_speak_now)
                 .setContentTitle(paused ? "Micrófono de Bellota en pausa" : "Bellota está escuchando")
                .setContentText(paused ? "El reconocimiento local está temporalmente pausado."
                        : Build.VERSION.SDK_INT >= 31
                        ? "Audio procesado por el reconocedor del dispositivo."
                        : "Android 7-11: sin conexión preferido, pero el proveedor puede requerir Internet.")
                .setCategory(Notification.CATEGORY_SERVICE)
                .setPriority(Notification.PRIORITY_LOW)
                .setOngoing(true)
                .addAction(android.R.drawable.ic_media_pause, "Detener", stopPendingIntent);
        return builder.build();
    }

    private void updateNotification() {
        if (!foregroundStarted) return;
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) manager.notify(NOTIFICATION_ID, buildNotification());
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager == null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                "Micrófono de Bellota", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Indica cuándo Bellota mantiene activo el reconocimiento de voz.");
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
    }

    private void startRecognition() {
        if (paused) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            sendStatus("Reconocimiento detenido: Android no concedió permiso de micrófono.");
            stopForeground(true);
            foregroundStarted = false;
            foregroundRunning = false;
            stopSelf();
            return;
        }
        if (recognizer == null) {
            recognizer = new ContinuousVoiceCommands(getApplicationContext(),
                    new ContinuousVoiceCommands.Listener() {
                        @Override public void onRecognized(String text) {
                            Intent event = new Intent(ACTION_RECOGNIZED);
                            event.setPackage(getPackageName());
                            event.putExtra(EXTRA_TEXT, text);
                            sendBroadcast(event);
                        }

                        @Override public void onStatus(String status) {
                            sendStatus(status);
                            if (status != null && (status.startsWith("No hay un servicio de reconocimiento")
                                    || status.startsWith("No hay un reconocedor de voz local")
                                    || status.startsWith("No hay un motor de reconocimiento on-device")
                                    || status.startsWith("Reconocimiento detenido: Android no concedió permiso"))) {
                                stopRecognition();
                                stopForeground(true);
                                foregroundStarted = false;
                                stopSelf();
                            }
                        }
                    });
        }
        recognizer.start();
    }

    private void stopRecognition() {
        if (recognizer != null) {
            recognizer.stop();
            recognizer = null;
        }
    }

    @Override public void onDestroy() {
        com.bellota.mascota.core.DebugLog.i("BellotaRecognitionService", "Servicio de reconocimiento detenido.");
        stopRecognition();
        foregroundStarted = false;
        foregroundRunning = false;
        startRequested = false;
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }
}
