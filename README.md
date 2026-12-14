# Chaski

Sistema para enviar pedidos de auxilio (SOS) cuando no hay Internet ni señal celular. El mensaje pasa de teléfono en teléfono hasta llegar a la central de rescatistas.

| Carpeta | Qué contiene |
| --- | --- |
| [`Chaski-App-Android`](Chaski-App-Android) | App Android (Kotlin, Jetpack Compose): Wi-Fi Direct, DTN y puente Bluetooth al nodo LoRa. Incluye el APK listo para instalar, `Chaski.apk`, y el firmware de los nodos ESP32. |
| [`Chaski-Central-Web`](Chaski-Central-Web) | Central web de rescatistas (Node.js): broker MQTT, conexión USB al Nodo B y panel de casos. |

Cada carpeta tiene su propio README con las instrucciones para compilar o arrancar.
