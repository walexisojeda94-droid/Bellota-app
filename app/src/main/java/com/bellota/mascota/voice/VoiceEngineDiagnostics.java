package com.bellota.mascota.voice;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.provider.Settings;
import android.speech.SpeechRecognizer;

import java.util.List;

/** Información de diagnóstico de los proveedores de reconocimiento instalados en Android. */
public final class VoiceEngineDiagnostics {
    private static final String RECOGNITION_SERVICE_ACTION = "android.speech.RecognitionService";
    private static final String VOICE_RECOGNITION_SERVICE_SETTING = "voice_recognition_service";

    private VoiceEngineDiagnostics() { }

    public static String localEngineReport(Context context) {
        StringBuilder out = new StringBuilder();
        boolean generalAvailable = false;
        boolean onDeviceAvailable = false;
        try {
            generalAvailable = SpeechRecognizer.isRecognitionAvailable(context);
        } catch (RuntimeException error) {
            out.append("Disponibilidad general: ERROR ")
                    .append(error.getClass().getSimpleName()).append(": ")
                    .append(safeMessage(error)).append('\n');
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                onDeviceAvailable = SpeechRecognizer.isOnDeviceRecognitionAvailable(context);
            } catch (RuntimeException error) {
                out.append("Disponibilidad on-device: ERROR ")
                        .append(error.getClass().getSimpleName()).append(": ")
                        .append(safeMessage(error)).append('\n');
            }
        }

        out.append("Servicio Android de reconocimiento: ")
                .append(generalAvailable ? "DISPONIBLE" : "NO DISPONIBLE").append('\n');
        out.append("Motor dedicado on-device: ")
                .append(Build.VERSION.SDK_INT < Build.VERSION_CODES.S ? "NO CONSULTABLE EN ESTA API"
                        : onDeviceAvailable ? "DISPONIBLE" : "NO DISPONIBLE").append('\n');

        String configured = null;
        try {
            configured = Settings.Secure.getString(context.getContentResolver(),
                    VOICE_RECOGNITION_SERVICE_SETTING);
        } catch (RuntimeException error) {
            out.append("Motor predeterminado: ERROR ")
                    .append(error.getClass().getSimpleName()).append(": ")
                    .append(safeMessage(error)).append('\n');
        }
        out.append("Servicio predeterminado Android: ")
                .append(configured == null || configured.trim().isEmpty()
                        ? "Android no expone el componente seleccionado"
                        : configured).append('\n');

        PackageManager pm = context.getPackageManager();
        List<ResolveInfo> services;
        try {
            services = pm.queryIntentServices(
                    new Intent(RECOGNITION_SERVICE_ACTION), PackageManager.MATCH_ALL);
        } catch (RuntimeException error) {
            out.append("Servicios instalados: ERROR ")
                    .append(error.getClass().getSimpleName()).append(": ")
                    .append(safeMessage(error)).append('\n');
            return out.toString();
        }

        out.append("Servicios de reconocimiento detectados: ")
                .append(services == null ? 0 : services.size()).append('\n');
        if (services != null) {
            for (ResolveInfo resolve : services) {
                ServiceInfo service = resolve == null ? null : resolve.serviceInfo;
                if (service == null) continue;
                String label;
                try {
                    CharSequence value = resolve.loadLabel(pm);
                    label = value == null ? service.name : value.toString();
                } catch (RuntimeException ignored) {
                    label = service.name;
                }
                boolean selected = configured != null
                        && (configured.contains(service.packageName)
                        || configured.contains(service.name));
                out.append(" - ").append(label)
                        .append(" | paquete=").append(service.packageName)
                        .append(" | servicio=").append(service.name)
                        .append(" | predeterminado=").append(selected ? "SÍ" : "NO")
                        .append(" | permiso=").append(service.permission == null
                                ? "ninguno" : service.permission)
                        .append('\n');
            }
        }
        if (services == null || services.isEmpty()) {
            out.append(" - Android no devolvió servicios con la acción de reconocimiento.\n");
        }
        return out.toString();
    }

    private static String safeMessage(Throwable error) {
        String message = error == null ? null : error.getMessage();
        return message == null || message.trim().isEmpty() ? "sin detalle" : message;
    }
}
