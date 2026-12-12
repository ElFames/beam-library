# Beam

Transporte P2P cifrado entre móviles y un PC en la misma red (N móviles : 1 PC), sin servidor:
descubrimiento, emparejamiento por código, canal cifrado, RPC, archivos y pantalla compartida.
Kotlin Multiplatform (Android, Desktop/JVM, iOS). Paquete `es.fames.beam`. No sabe nada de lo que
transporta.

Para usarlo como submódulo de git:

```kotlin
// settings.gradle.kts del proyecto que lo usa (submódulo en ./Beam)
include(":beam")
project(":beam").projectDir = file("Beam/beam")
```

Docs: [BEAM.md](BEAM.md) (protocolo) y [SCREEN.md](SCREEN.md) (pantallas).

## License

Licensed under the [Apache License 2.0](LICENSE).
