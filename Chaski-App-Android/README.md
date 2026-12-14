# Chaski · App Android

App Android que envía pedidos de auxilio (SOS) entre teléfonos cercanos sin Internet ni red celular. Los teléfonos se conectan por Wi-Fi Direct y guardan cada mensaje hasta poder reenviarlo (DTN), con prioridad para los SOS. El modo Rescatista entrega los SOS a un nodo LoRa por Bluetooth para que lleguen a la central.

Universidad Privada de Tacna (UPT).

| Carpeta | Contenido |
| --- | --- |
| `app/` | App Android (Kotlin, Jetpack Compose, Room, DataStore) |
| `firmware/nodo_a/` | Nodo A (ESP32 + LoRa SX1278, 433 MHz): puente Bluetooth clásico ↔ LoRa |
| `firmware/nodo_b/` | Nodo B (ESP32 + LoRa): receptor conectado por USB a la central web |
| `Chaski.apk` | APK listo para instalar |

## Instalar

Copia `Chaski.apk` al teléfono (Android 8.0 o superior) y ábrelo. Al primer inicio, la app pide los permisos de Wi-Fi Direct, ubicación, Bluetooth y notificaciones.

## Compilar

Requiere Android Studio con JDK 17 o superior y el SDK de Android.

```bash
./gradlew :app:assembleRelease
```

Para firmar la versión release, crea una clave con `keytool` y un archivo `keystore.properties` en esta carpeta (no se sube al repositorio):

```properties
storeFile=chaski-release.jks
storePassword=...
keyAlias=chaski
keyPassword=...
```

Sin ese archivo, `assembleRelease` genera un APK sin firmar. Guarda la clave y sus contraseñas en un lugar seguro: sin ellas no se pueden publicar actualizaciones.
