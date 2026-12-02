# Arquitectura de motores conversacionales de Bellota

## Decisión de producto

- OpenAI Realtime es el proveedor online principal.
- Gemini Live es el segundo proveedor online, integrado mediante WebSocket con token efímero restringido.
- La voz y conversación local permanecen como respaldo operativo.
- La memoria, personalidad, estado emocional, autonomía, comandos y funciones propias de Bellota pertenecen a la aplicación, no a los proveedores.
- No se incorporan otros motores en esta etapa. XiaoZhi fue retirado.

## Conexión manual de motores (vigente)

Bellota **no elige ni cambia de motor por su cuenta**. En el menú de vinculación hay tres opciones: **OpenAI Realtime**, **Gemini Live** y **Voz local**.

- Cada opción online conecta únicamente ese proveedor. Si falla, la sesión se cierra, se devuelve la escucha a la voz local y el motivo (motor, categoría de fallo y detalle del proveedor) queda visible en el menú y en el registro de diagnóstico. No hay failover OpenAI → Gemini ni reintentos o reconexiones automáticas entre motores; reconectar es una acción manual.
- `VoiceProviderManager` se usa con un único proveedor; su soporte de failover sigue disponible y probado, pero no se utiliza.
- Los tokens efímeros de Gemini se usan contra el endpoint WebSocket `v1alpha` (`BidiGenerateContentConstrained`), como indica la documentación de Google. La emisión del token sigue siendo `v1beta/auth_tokens`.
- Los errores del Worker incluyen el campo `upstream` (proveedor, HTTP, código, tipo, parámetro y mensaje, ya saneados) para ver en qué punto falla cada proveedor. **Requiere volver a desplegar el Worker.**
- El informe de diagnóstico de Bellota no se modificó.

## Reglas de seguridad y continuidad

1. Ninguna clave API permanente de OpenAI o Google se almacena en el APK, recursos, preferencias ni código fuente.
2. Las credenciales temporales se solicitan al backend controlado por Bellota y se mantienen el tiempo mínimo necesario en memoria.
3. La app no solicita códigos temporales ni renovaciones de autorización al usuario.
4. Los errores de autenticación, red, cuota, proveedor y audio se distinguen.
5. La reconexión debe tener límites, evitar bucles y no duplicar mensajes ni acciones.
6. El contexto se reconstruye desde la memoria local y un conjunto acotado de turnos.
7. Un cambio de proveedor no se considera exitoso hasta que el proveedor destino confirma que la sesión está lista.
8. El modo local debe permanecer disponible aunque fallen los proveedores online.

## Estado implementado

- Contrato común `VoiceProvider` y coordinador `VoiceProviderManager`, con pruebas JVM.
- Adaptadores `OpenAIRealtimeWebRtcProvider` (WebRTC) y `GeminiLiveProvider` (WebSocket) coordinados por `VoiceProviderManager` desde `VoiceSessionService`.
- Worker Cloudflare con clave fija del propietario y credenciales efímeras de OpenAI y Gemini.
- D1 y secretos principales configurados; migraciones de retención aplicadas.
- Memoria, personalidad y herramientas propias de Bellota separadas de la implementación del proveedor.
- Reconocimiento local en un Foreground Service.
- `VoiceSessionService` es el propietario foreground de los proveedores online; `MainActivity` inicia y controla la sesión, pero no administra el transporte. La continuidad con pantalla apagada requiere la validación física final.

## Gemini Live: integración y certificación operativa

La documentación vigente de Gemini Live describe un transporte WebSocket bidireccional. Para clientes móviles, el diseño de Bellota debe usar un token efímero de un solo uso emitido por el backend, nunca una API key de Google dentro del APK. El cliente enviaría audio PCM16 mono a 16 kHz y procesaría audio PCM16 de salida a 24 kHz; la configuración inicial debe fijar el modelo, la modalidad de audio y las instrucciones de Bellota.

La integración fija API `v1beta`, modelo `gemini-3.8-live`, endpoint WebSocket `BidiGenerateContent` y emisión REST de tokens efímeros `auth_tokens`. Android recibe un token de un solo uso; la clave permanente permanece en Cloudflare. La configuración de token y el mensaje `setup` usan el mismo modelo, instrucciones, herramientas y configuración de audio.

La integración implementada incluye:
- secreto `GEMINI_API_KEY` solo en Cloudflare Worker (pendiente de cargar en el entorno de producción);
- endpoint autenticado `/v1/gemini/live-token` del Worker para emitir token efímero de un solo uso y acotado al modelo/configuración;
- adaptador Android `GeminiLiveProvider` que implementa `VoiceProvider`;
- captura y reproducción de audio, interrupciones, fin de turno, transcripciones y errores;
- asociación de herramientas con proveedor y generación de sesión;
- expiración, renovación, reanudación con `sessionResumptionUpdate.newHandle` y recuperación acotada;
- pruebas JVM del orden de failover y aislamiento de herramientas; pruebas Worker y Android Lint en CI. La validación real de audio y del token Gemini queda pendiente de cargar el secreto Google.

Firebase AI Logic ofrece una ruta Android, pero su integración Live figura en developer preview y tiene limitaciones de interrupción; no se adopta como base de certificación estable.

## Segundo plano

El reconocimiento local funciona como Foreground Service independiente. OpenAI y Gemini son administrados por `VoiceSessionService`, también foreground, con persistencia cifrada de configuración y restauración cuando la Activity vuelve a primer plano. La prueba de pantalla apagada y recuperación prolongada en dispositivos físicos sigue siendo obligatoria.

## Criterios de aceptación del conjunto

- No hay claves permanentes en APK, repositorio, logs ni preferencias.
- La clave fija del propietario no vence ni rota. El backend emite credenciales temporales de proveedor sin exponer las claves API permanentes.
- Los errores permanentes no se reintentan indefinidamente.
- No hay respuestas ni herramientas duplicadas al reconectar o cambiar de proveedor.
- La memoria y personalidad sobreviven a sesiones y cambios de proveedor.
- OpenAI, Gemini y el modo local se coordinan mediante el contrato común; la ruta Gemini requiere completar el secreto y la prueba física.
- Android 7/API 24 y Android 12/API 31 son plataformas obligatorias; API 27 también forma parte de la matriz de regresión.
- La distribución privada usa APK firmado y verificación de identidad del certificado.
- Compilar y pasar emuladores no sustituye las pruebas reales de audio, segundo plano y red.
