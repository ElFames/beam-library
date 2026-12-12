# Beam — protocolo de transporte P2P entre dispositivos


Beam es la capa de transporte (paquete `es.fames.beam` del módulo `beam` de este repo, entrada
`BeamSdk.init(storage, appId)`) y se puede usar sola, sin nada de IA. Conecta
uno o varios móviles con un ordenador (Desktop) sobre la misma red, sin ningún
servidor intermedio: descubrimiento, emparejamiento, cifrado y mensajería (texto y
archivos). Beam no sabe nada del contenido que transporta ni de para qué se usa —
eso lo decide quien consuma la librería.

```
┌──────────────┐                                ┌──────────────────────┐
│  HUB (móvil)  │◄──────────────────────────────►│  NODE 1 (pc)          │
│ (Android/iOS) │      1:N — ver §2               │  NODE 2 (pc)          │
│               │                                 │  NODE N (lavadora...) │
└──────────────┘                                └──────────────────────┘

Cuando no hay red compartida: el móvil comparte su propia conexión (hotspot local en
Android, Hotspot personal en iOS) y el PC se une a ella — ver §9.
```

Uso: `BeamSdk.init(storage, appId)` y luego `start(nombre, PeerRole.HUB | PeerRole.NODE,
deviceType)`. El `appId` es obligatorio: separa las redes de apps distintas y de él salen
los puertos (§12).

---

## 1. Qué es Beam

Capacidades: descubrimiento de peers en la red local, emparejamiento por código,
canal cifrado punto a punto, y envío de mensajes (texto y archivos)
entre un móvil y cualquier número de Desktops vinculados.

## 2. Roles, cardinalidad y topología

Cada dispositivo arranca con un papel (`PeerRole`) y un tipo en texto libre (`deviceType`):

| Papel | Quién | Puede tener activos | En el emparejamiento |
|---|---|---|---|
| `HUB` | el móvil | como mucho **1 nodo** (su PC) | teclea el código |
| `NODE` | cualquier otro (`"pc"`...) | **cualquier número de hubs** (móviles) | tiene el código (en pantalla, o impreso si no tiene) |

El `deviceType` no cambia el protocolo: sirve para enseñarlo y para que la IA sepa qué es
cada cosa. Esta asimetría no es una limitación de red — una misma WiFi admite muchos clientes
a la vez — es una regla de la propia librería:

- **Vincular un hub nuevo en un nodo nunca desactiva los hubs ya vinculados** (el PC vincula
  móviles con `DeviceHistoryStore.link(..., exclusive = false)`).
- **Vincular un nodo nuevo en un hub desactiva el nodo anterior** (`exclusive = true`): se le avisa
  con `LinkStateChanged(DESVINCULADO)` y se cierra su sesión.
- **Un nodo siempre tiene código** (§6), también con hubs ya activos, y acepta en el handshake a un
  hub desconocido (registro temporal hasta el `PairCodeSubmit`).

Fuera de alcance (no implementado): emparejamiento hub↔hub o nodo↔nodo.

### 2.1 Segundo socket para lo pesado (BULK)

Cada sesión es un socket TCP por peer. Lo pesado (trozos de archivo, fotogramas de pantalla)
va por un **segundo socket por peer y sentido**, para que no bloquee al principal (control, RPC,
chat, pasos de la IA):

- Lo abre quien va a mandar algo pesado, la primera vez, hacia el `tcpPort` que el otro anunció
  en su `HandshakeHello`. Mismo handshake y mismo cifrado, con `purpose = "bulk"`.
- Quien lo recibe solo lo acepta de un peer vinculado y con sesión principal abierta. **No es
  otra sesión**: no cambia `connectedPeers` ni sustituye a la principal, y se cierra con ella.
- Por él solo van mensajes de aplicación; el control va siempre por el principal.
- **Nunca se cambia de socket a mitad de una secuencia** (los trozos de un archivo deben llegar
  en orden, y entre sockets no lo hay): si el BULK no se puede abrir, esa sesión manda lo pesado
  por el principal hasta que se cierre; si se rompe a mitad, ese envío falla y el siguiente abre
  otro.

## 3. Estados de vinculación (`LinkState`)

Estado compartido por los dos lados (hub, nodo), tanto para el estado local
de un dispositivo como para cada entrada de su historial de peers:

| Estado | Significado |
|---|---|
| `FABRICA` | Nunca se ha emparejado (o se ha desvinculado y ha vuelto aquí). |
| `DESCUBRIENDO` | Visible/anunciándose, sin ningún intento de emparejamiento en curso. |
| `VINCULANDO` | Handshake de emparejamiento en curso (código ya enviado, esperando confirmación). |
| `VINCULADO` | Emparejado y activo. |
| `DESVINCULADO` | Se ha desvinculado (por el usuario, o por propagación desde el otro lado). |

## 4. Modelo de datos: historial de dispositivos

```kotlin
enum class LinkState { FABRICA, DESCUBRIENDO, VINCULANDO, VINCULADO, DESVINCULADO }
enum class PeerRole { HUB, NODE }

data class LinkedDevice(
    val deviceId: String,
    val role: PeerRole,
    val deviceType: String,     // "movil", "pc", "lavadora"... texto libre
    val name: String,
    val publicKeyBase64: String,
    val state: LinkState,
    val active: Boolean,
)
```

`DeviceHistoryStore` guarda un histórico de todos los peers con los que se ha
intentado/logrado vincular, cada uno con su propio estado — no solo "confío en
este id", el histórico completo.

`deviceId` es `SHA-256(clave pública)[:16]` en hex, derivado de la identidad
estable del dispositivo (§8).

## 5. Mensajes de control

Además de los mensajes de aplicación (texto, archivos), Beam usa estos mensajes
de protocolo, cifrados igual que cualquier otro mensaje pero con un `type`
reservado para que ambos lados los distingan del payload normal:

```kotlin
@Serializable
sealed class ControlMessage {
    @Serializable data class LinkStateChanged(val state: LinkState) : ControlMessage()
    @Serializable @SerialName("pair_code_submit") data class PairCodeSubmit(val code: String) : ControlMessage()
    @Serializable @SerialName("pair_code_result") data class PairCodeResult(val success: Boolean) : ControlMessage()
}
```

## 6. Flujo de emparejamiento (código del nodo)

Es el único flujo de emparejamiento que existe en Beam (`pairWithCode`):

1. Un nodo genera un código corto (6 dígitos) y lo muestra de forma continua en pantalla.
   Siempre tiene uno (puede tener N hubs) y lo cambia tras cada vinculación y tras cada código
   erróneo, así no se puede probar por fuerza bruta.
2. El hub descubre el nodo por beacon y lo lista. Funciona igual si comparten la
   WiFi de casa/oficina o si comparten la conexión que el propio móvil comparte
   (§9) — el protocolo no distingue entre esos casos.
3. El usuario selecciona el nodo, lee el código y lo teclea en el hub.
4. El hub manda `PairCodeSubmit(code)`. Si coincide con el que el nodo está
   mostrando (y quien lo manda es un hub), ambos pasan a `VINCULADO` (`active =
   true`): el nodo persiste el `deviceId` del hub (sin desactivar otros hubs ya activos),
   el hub persiste el del nodo (desactivando el nodo activo anterior, al que avisa).
5. A partir de aquí la reconexión es automática: no se vuelve a pedir el código.
   En cuanto comparten red, el beacon/handshake normal los reconecta porque cada
   uno ya tiene al otro como `active = true`.
6. Una vez vinculados, ambos pueden enviarse texto y archivos libremente por el
   canal ya cifrado.

**Código erróneo:** el nodo contesta `PairCodeResult(false)`, cierra la sesión y cambia de
código. Un intento de conexión de un dispositivo que no es hub, no está vinculado y no trae
intención de emparejar se rechaza en el handshake, sin tocar el historial.

**Dispositivos sin pantalla**: pendiente para cuando se añadan. Necesitarán un código fijo
(impreso en una etiqueta) y, por eso mismo, un límite de intentos: un código fijo de 6
dígitos se puede probar por fuerza bruta desde la misma WiFi, el aleatorio de ahora no.

## 7. Propagación de desvinculación

- El usuario desvincula un Desktop desde el móvil → el móvil marca esa entrada
  `active = false, state = DESVINCULADO` en su historial.
- El Desktop no lo sabe todavía: sigue mandando beacons/intentando hablar.
- En cuanto el Desktop contacta al móvil, el móvil responde
  `LinkStateChanged(DESVINCULADO)` en vez de tratarlo como peer válido.
- El Desktop recibe esto y se pone `state = DESVINCULADO` también.
- Mismo mecanismo simétrico en la otra dirección (Desktop desvincula al móvil).

## 8. Criptografía del canal

Cada dispositivo tiene una identidad estable: par de claves **EC P-256
(secp256r1)**, generado una vez y persistido (`DeviceIdentity`); `deviceId` es
`SHA-256(clave pública)[:16]` en hex.

El handshake, en cada conexión nueva:

1. Cada lado firma una clave **ECDH efímera nueva** (una por conexión, nunca
   reutilizada) con `SHA256withECDSA` usando su clave de identidad — así el otro
   lado verifica que la efímera viene de quien dice ser, sin que la identidad
   participe directamente en el cifrado.
2. Acuerdo de claves por **ECDH** sobre esas efímeras → forward secrecy real: si
   se compromete la clave de identidad, las sesiones ya cerradas siguen siendo
   indescifrables porque las efímeras ya se descartaron.
3. Clave de sesión: `SHA-256(secreto_ECDH || constante_fija_de_dominio)` — la
   constante es pública e igual para todos (etiqueta de separación de dominio,
   no un salt aleatorio).
4. Cifrado de mensajes: **AES-256-GCM**, IV aleatorio de 96 bits por mensaje, tag
   de 128 bits.

Implementación: `BeamCrypto`/`SecureChannel` (jvmCommon vía `java.security`/
`javax.crypto`; iOS vía CryptoKit por cinterop,
`native/ios/BeamCryptoKit.swift`). Equivalente en espíritu a TLS con ECDHE +
autenticación por firma.

## 9. Compartir red sin router

Beam descubre y empareja por beacon UDP + handshake TCP — funciona en cuanto
móvil y Desktop comparten la misma red WiFi (§6). Cuando no hay ninguna red que
compartir (fuera de casa/oficina), es el propio móvil quien comparte su conexión
con el Desktop:

- **Android**: `WifiManager.startLocalOnlyHotspot()` — levanta un hotspot
  temporal con SSID/clave aleatorios. No comparte internet a propósito
  (restricción de la API): solo sirve para que el Desktop se una y compartan
  red para Beam.
- **iOS**: Hotspot personal (Ajustes → Hotspot personal, o el Centro de
  Control), activado a mano por el usuario — Apple no expone ninguna API para
  que una app de terceros lo active. A diferencia del de Android, este sí
  comparte internet real (datos móviles).
- En ambos casos, el Desktop se une a esa red igual que a cualquier WiFi
  (`WifiJoiner`/`DesktopWifiJoiner`), tecleando el SSID/clave que el móvil
  muestra en pantalla. En cuanto están en la misma red, el beacon y el handshake
  de Beam funcionan igual que en cualquier WiFi, sin código adicional.

Limitaciones:

- **Android**: el Desktop no recibe internet a través del hotspot local (es
  "solo local" por diseño de la API).
- **iOS**: el Hotspot personal sí da internet, pero activarlo es un paso manual
  del usuario en Ajustes, no algo que la app pueda automatizar.
- Beam es P2P y 100% offline: nunca pasa por un servidor. Sigue aplicando el
  límite de proximidad real — esto no sustituye a "estar en el mismo sitio",
  solo evita depender de que ya exista una red compartida.

## 10. Mensajes de aplicación (`send`/`observeIncoming`)

Beam no sabe nada del contenido que transporta: la app consumidora define sus
propias clases `@Serializable` (a mano, o generadas por su propio codegen) y
las envía/recibe con:

```kotlin
suspend fun <T> send(peerId: String, data: T, serializer: KSerializer<T>, onProgress: ((Float) -> Unit)? = null): BeamResult<Unit>
fun <T> observeIncoming(serializer: KSerializer<T>): Flow<Pair<String, T>>
```

Por debajo, el texto en claro de cada frame cifrado lleva una cabecera mínima
(`BeamFrame`, invisible para la app) en vez de un envelope JSON:

```
C<json de ControlMessage>          ← protocolo de Beam (§5)
A<type>\n<json del payload>        ← mensaje de aplicación
```

`type` es `serializer.descriptor.serialName` (el nombre completo de la clase
de la app) — nunca se declara a mano. La capa de conexión separa control de
aplicación mirando solo el primer byte, y `observeIncoming<T>` descarta por
`type` sin tocar el payload, así que dos tipos de aplicación con una forma
JSON parecida no pueden cruzarse ni decodificarse en el suscriptor
equivocado. La cabecera va dentro del cifrado, así que AES-GCM la autentica.

Antes era un `Envelope(type, payload: JsonElement)`: cada suscriptor y el
`readLoop` decodificaban y parseaban el mensaje entero solo para leer el tipo,
y con un archivo de unos MB eso multiplicaba las copias en memoria hasta dar
`OutOfMemoryError` en Android. El formato no es compatible con el anterior:
ambos peers tienen que llevar la misma versión de Beam.

**Ojo: `observeIncoming` no guarda nada para quien llegue tarde.** Por debajo es
un `SharedFlow` sin `replay`: un mensaje que llega cuando nadie lo está
recolectando se pierde. La app debe suscribirse en algo que viva lo mismo que
ella (no en una pantalla que se compone y se descompone al cambiar de pestaña):
`composeApp` recoge los `MediaMessage` en `App.kt` por esto mismo. Para petición/respuesta,
usar `request`/`serve` (§10.1), que no tienen este problema.

### 10.1 Petición/respuesta (`request`/`serve`)

```kotlin
suspend fun <Req, Res> request(peerId: String, request: Req, requestSerializer: KSerializer<Req>, responseSerializer: KSerializer<Res>, timeoutMs: Long = 30_000): BeamResult<Res>
fun <Req, Res> serve(requestSerializer: KSerializer<Req>, responseSerializer: KSerializer<Res>, handler: suspend (peerId: String, request: Req) -> Res): BeamRegistration
```

Va sobre los mismos mensajes de aplicación, sin cambiar la trama: la correlación va en el
`type` (`rpc.req|<id>|<serialName>`, `rpc.res|<id>`, `rpc.err|<id>`) y el JSON de la petición y
la respuesta viaja tal cual, sin envolverlo en otro JSON (un adjunto grande no se copia ni se
escapa dos veces). Los manejadores los atiende un colector que vive lo mismo que el
`BeamApplication`, así que no les afecta lo de `observeIncoming` y la falta de replay. Falla
en el acto (no al timeout) si el otro lado no atiende ese tipo, si su manejador lanza o si se
pierde la conexión mientras se espera.

### 10.2 Archivos (`sendFile`/`incomingFiles`)

```kotlin
suspend fun sendFile(peerId: String, source: BeamFileSource, description: String = "", onProgress: ((Float) -> Unit)? = null): BeamResult<String>
val incomingFiles: SharedFlow<ReceivedBeamFile>          // ya en disco: ReceivedBeamFile.path
suspend fun awaitIncomingFile(transferId: String, timeoutMs: Long = 60_000): ReceivedBeamFile?
```

De disco a disco y por trozos, con memoria constante sea cual sea el tamaño (probado: 100 MB
con 128 MB de heap):

```
A beam.file_begin\n{"transferId","name","mimeType","size","description"}
A beam.file_chunk|<transferId>\n<hasta 128 KiB de bytes tal cual>     ← binario, sin base64
...
A beam.file_end\n{"transferId"}           (o beam.file_abort con el motivo)
```

Cada trozo es su propia trama cifrada, así que entre trozo y trozo pasan otros mensajes (RPC,
chat): el socket no queda ocupado durante todo el archivo. Quien recibe escribe en
`<BeamStorage.filesDirectory>/received/<nombre>.part` y lo renombra al llegar `file_end` con el
tamaño anunciado; si falta o sobra algo, si llega `file_abort` o si se pierde la conexión, el
`.part` se borra. El nombre se limpia (sin rutas) y no pisa uno existente (`foto (1).jpg`).
`BeamFileSource` puede ser una ruta, unos bytes o lo que la app sepa abrir como flujo (en
Android, un `content://` sin copiarlo a memoria). Un `BeamStorage` sin `filesDirectory` no
acepta archivos.

`MediaMessage` (archivo entero en JSON + base64) queda obsoleto.

## 11. Particularidades de iOS (descubrimiento y reconexión)

Comprobado en un iPhone SE con iOS 18.7 contra el Desktop:

- **Permiso de "Red local"**: sin él, iOS deja *recibir* (beacons, conexiones TCP entrantes)
  pero bloquea las conexiones salientes a la LAN con `EHOSTUNREACH` ("No route to host"). El
  aviso sale una sola vez; si se rechaza, hay que activarlo en Ajustes › Privacidad y seguridad ›
  Red local. `pairWithCode` reintenta la conexión durante el timeout por si el aviso está en
  pantalla, y si no lo consigue lo dice en el error.
- **Broadcast**: sin el entitlement de multicast de Apple, el broadcast a 255.255.255.255 falla
  (`EHOSTUNREACH`), pero recibirlo sí funciona. Por eso **todo peer contesta cada beacon con un
  beacon unicast** a quien lo mandó (como mucho uno por intervalo y por IP): basta con que el
  broadcast funcione en un lado para que se descubran los dos. Además se manda al broadcast
  dirigido de cada subred (p. ej. 192.168.1.255).
- **Quién reconecta**: el desempate por id decide quién inicia, pero si al que le toca no oye
  al otro, tras ~2 beacons sin conexión inicia el otro. Si llegan dos conexiones, la más nueva
  sustituye a la anterior (también cuando el otro lado reconecta con una sesión que aquí aún
  parecía viva).
- **Segundo plano**: al volver a primer plano se reabren los sockets de escucha (iOS puede
  haberlos invalidado) y se manda un beacon en el acto. Las sesiones TCP llevan keepalive corto
  (~20 s) para detectar un peer que desapareció sin cerrar.
- Los sockets POSIX de iOS (`PosixSocket.kt`) llevan `SO_NOSIGPIPE` (escribir a un peer que
  cerró mataba la app), `connect` con timeout, `accept` con `poll` (para que `stop()` suelte el
  puerto) y todo lo bloqueante va en `Dispatchers.IO`, no en `Default`.

## 12. Varias apps con Beam: `appId` y puertos

Cada app pasa su `appId` a `BeamSdk.init(storage, appId)`.

- **Puerto de descubrimiento (UDP)**: `BeamPorts.discoveryPort(appId)`, FNV-1a de 32 bits
  sobre los bytes UTF-8 del `appId`, en el rango 40000–48999. Todos los dispositivos de una
  app calculan el mismo sin configurar nada; apps distintas caen en puertos distintos (1
  entre 9000 de coincidir). El socket se abre **sin** `SO_REUSEADDR` en JVM: si a otra app
  del mismo dispositivo le ha tocado el mismo, `start()` deja el estado en `Error` con un
  mensaje claro, y la app puede forzar otro con `BeamSdk.init(storage, appId, discoveryPort =
  ...)` (todos sus dispositivos tienen que usar el mismo).
- **Puerto TCP**: lo elige el sistema al arrancar (`tcpPort`) y va en el beacon. No puede
  chocar. En iOS, al reabrir el servidor (vuelta a primer plano) se intenta el mismo de antes.
- **Aislamiento**: el `appId` va en el beacon (los de otra app se ignoran) y en el
  `HandshakeHello` (una conexión de otra app se corta y el emparejamiento falla con "Ese
  dispositivo es de otra app").

Se descartó compartir un único puerto entre apps (`SO_REUSEPORT`): Beam contesta cada beacon
con un beacon unicast (§11), y un unicast solo le llega a uno de los sockets del puerto.

