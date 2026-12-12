# Pantallas compartidas (`es.fames.beam.screen`)

Ver la pantalla de otro dispositivo vinculado en tiempo real: desde el móvil, la de cada PC;
desde un PC, la del móvil. Capa propia sobre Beam, sin IA (`LayeringTest` lo vigila).

```kotlin
val screens = BeamScreens(beam, capturer = DesktopScreenCapturer())   // null = no deja ver la suya
val watch = screens.watch(peerId, ScreenQuality.THUMBNAIL)            // mirar la de otro
watch.frame            // StateFlow<ScreenFrame?>: el último JPEG, nunca una cola
watch.state            // Starting → Live → Ended(motivo)
watch.setQuality(ScreenQuality.FULL)
watch.stop()
screens.sharingWith    // a quién se le está enseñando la propia
screens.stopSharing()
```

## Protocolo

| Mensaje | Socket | Qué |
|---|---|---|
| `screen.start` → `screen.start_result` | principal (RPC) | Pide la pantalla con una calidad (ancho, fps, calidad JPEG). Espera hasta 60 s: en Android el usuario tiene que aceptar el permiso. |
| `screen.update` → `screen.update_result` | principal (RPC) | Cambia la calidad al vuelo (miniatura ↔ grande). |
| `screen.stop` | principal (aviso) | En los dos sentidos: quien mira ya no quiere, o quien comparte ya no da. |
| `A screen.frame\|<streamId>\n<jpeg>` | **BULK** | Cada fotograma, en binario. |

## Ritmo: solo el más reciente

- Quien comparte **captura justo antes de enviar** y no captura el siguiente hasta que el
  anterior ha salido entero. Si la red o quien mira va lento, TCP frena la escritura y los
  estados intermedios de la pantalla simplemente no se capturan: nunca hay cola de fotogramas
  viejos. Además, como mucho `maxFps`.
- Quien mira solo guarda el último fotograma, y la app solo decodifica el último (`collectLatest`).
- Probado (`BeamScreensTest`): con fotogramas de 2 MB a 60 fps pedidos, lo capturado y lo
  recibido van a la par.

## Captura por plataforma

| | Cómo | Notas |
|---|---|---|
| Desktop | `DesktopScreenCapturer` (`java.awt.Robot` + JPEG) | Pantalla principal. **macOS**: ver abajo. |
| Android | `AndroidScreenCapturer` (`MediaProjection` + `ImageReader`) | Consentimiento del sistema en cada sesión (lo lanza la app: `requestConsent`). Servicio en primer plano `BeamScreenCaptureService` de tipo `mediaProjection` (obligatorio desde Android 14), con notificación. Si la pantalla no cambia, no se manda nada nuevo. |
| iOS | Por defecto, ReplayKit dentro de la app (`IosInAppScreenCapturer`, en la app que integra Beam): solo la app, sin extensión. Opcional: Broadcast Upload Extension + `IosBroadcastShare` / `IosBroadcastSender` | Ver abajo (la extensión). |

### macOS: permiso de Grabación de pantalla

Sin el permiso, macOS no da error: la captura sale "censurada", con solo la barra de menús, el
fondo y las ventanas del **propio proceso** (las demás apps no aparecen). Para no mandar eso,
`DesktopScreenCapturer.start()` pregunta antes a CoreGraphics (`CGPreflightScreenCaptureAccess`,
por JNA). Si falta el permiso:

- lo pide al sistema (`CGRequestScreenCaptureAccess`: la primera vez sale el aviso y la app aparece
  en Ajustes del Sistema › Privacidad y seguridad › Grabación de pantalla);
- no arranca, y `ScreenCapturer.unavailableReason` explica qué hacer. Ese texto llega a quien mira
  como motivo de `WatchState.Ended`, y se ve en su pantalla.

El permiso es del proceso que lanza la JVM: la `.app` empaquetada, o Terminal/el IDE si se lanza
con `./gradlew run`. macOS no lo aplica hasta **cerrar y volver a abrir** ese proceso.

Formato MJPEG (cada fotograma un JPEG independiente). H.264 queda para más adelante.

## iOS con Broadcast Upload Extension (opcional; para ver la pantalla entera)

iOS solo deja capturar la pantalla entera desde una *Broadcast Upload Extension*: otro proceso,
que arranca el usuario pulsando "Iniciar emisión" (ninguna app puede saltarse ese paso), y
mientras tanto la app queda en segundo plano y **suspendida**. Así que los fotogramas no los
manda la app sino la extensión, que **abre ella el socket BULK** hacia el PC (§ Protocolo) con la
identidad del móvil:

1. El PC pide la pantalla (`screen.start`). La app (abierta) deja en el **App Group**
   (`group.es.fames.appintegration`) a quién mandar: IP, puerto, `streamId` y calidad
   (`IosBroadcastShare`), y abre el panel del sistema.
2. El usuario pulsa "Iniciar emisión". La extensión (`SampleHandler.swift`) lee la petición,
   conecta con `IosBroadcastSender` (Kotlin, el framework de la app, sin Compose por el límite
   de ~50 MB de una extensión) y avisa por el App Group; entonces la app contesta que sí.
3. Cada fotograma de ReplayKit: si no se está enviando otro y toca por `maxFps`, se escala, se pasa
   a JPEG (Core Image) y se manda como `screen.frame|<streamId>`. Si no, se descarta.
4. Al dejar de mirar, el PC le cierra el socket; a la extensión le falla la escritura y termina la
   emisión sola (la app suspendida no se enteraría del `screen.stop`).

La identidad de Beam de la app vive en los `NSUserDefaults` del App Group (`IosBeamStorage.shared`,
que la primera vez copia la que hubiera en los de la app). El PC acepta un BULK suelto, sin sesión
principal, de un dispositivo **vinculado** (la sesión de la app suspendida puede caerse), y no da
por perdida una pantalla mientras sigan llegando fotogramas.

Probado en el simulador (`IosBroadcastTest`) todo menos ReplayKit y el panel: petición por el App
Group → emisor con la identidad compartida → BULK → fotogramas en el PC → cortar al dejar de mirar.
ReplayKit solo funciona en un iPhone de verdad.

