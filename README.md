# MALLA-SOS · Dashboard de la central

Página web de la **central de rescatistas**. La laptop de la central tiene el **Nodo B** (ESP32 + LoRa) conectado por **cable USB**. Los SOS y chats se muestran al recibirse, sin esperar al guardado en la laptop. La rapidez depende de la conexión y los reintentos. **No usa internet.**

```
Víctima → … → voluntario ──LoRa──► Nodo B (ESP32) ──cable USB (puerto COM)──► Laptop central
                                                                                 · server.js lee el puerto COM
                                                                                 · broker MQTT local
                                                                                 · sirve la página
                                                          Wi-Fi local, sin internet ──► otras pantallas (opcional)
```

## Cómo usarlo (Windows)

Requisito: **Node.js 20 o más nuevo**. La primera vez se necesita internet para instalar las dependencias; después ya no.

Enchufa el ESP32 por cable USB y haz **doble clic en `iniciar.bat`**.
El iniciador comprueba las dependencias y las instala o repara si faltan; para ello necesita internet.

Se abre **http://localhost:8080** en el navegador.

**Elegir el puerto COM:** pulsa **"Nodo B"** arriba a la derecha, elige el puerto del ESP32 (los que parecen ESP32 salen marcados) y pulsa **Conectar**. Si solo hay un ESP32 enchufado, se conecta solo al arrancar.

> Si dice que no puede abrir el puerto, ciérrale el Monitor Serie al Arduino IDE: solo un programa a la vez puede usar el puerto COM.

Con la terminal también se puede: `npm start` o `npm start -- --puerto COM5`.

**Otras pantallas** (opcional): las laptops, tablets o celulares conectados al mismo Wi-Fi (sin internet) abren `http://<IP de la laptop>:8080`. La IP aparece en la consola al arrancar.

## Qué hace la página

- Cada SOS muestra: **tipo** (Herido, Atrapado, Médico, Incendio u Otro, igual que en la app), gravedad, personas, código de zona, GPS (si está disponible), mensaje y datos de la red (RSSI, SNR, saltos restantes e ID).
- Ordena primero los **pendientes** y, dentro de ellos, los **más graves**.
- Con cada SOS nuevo suena un pitido, sale un aviso y llega una notificación de Windows si estás en otra pestaña.
- **Vamos en camino** envía `ACK,<id>` al teléfono por Nodo B y Nodo A. **Marcar atendido** envía `DONE,<id>`. El teléfono guarda el estado y devuelve `RCV,<comando>,<id>`; hasta recibirlo, la página indica que la respuesta está pendiente y el servidor reintenta.
- **Chat** abre una conversación exclusiva del SOS. La central reintenta sus mensajes hasta que los guarda un rescatista; ese recibo no confirma que el vecino los haya leído.
- **Guardado pendiente** identifica un SOS o chat recibido que aún no se ha guardado en la central. Las acciones sobre un SOS esperan a que se guarde. Si falla el disco se muestra un error y Nodo B vuelve a enviar el evento; el servidor no lo confirma hasta guardarlo.
- **Registro técnico**: lo que entra y sale por el cable, tal cual (trama en hex, repetidos descartados, ACK enviados). Sirve para la exposición y para depurar con el electrónico.
- **Exportar a Excel (CSV)**.
- Los SOS **repetidos** (mismo origen + secuencia) se descartan.
- Se guarda en `datos/historial.json`, que contiene información sensible y crece sin borrado automático. Respáldalo de forma privada; no lo publiques ni lo reinicies porque contiene los identificadores usados para las respuestas.

## Para el electrónico: qué manda el ESP32 por el cable

- Serial USB a **115200 baudios**, una línea por mensaje terminada en `\n`.
- Por cada paquete recibido por LoRa:

```
MSG,<bytes del paquete LoRa en hexadecimal>,<RSSI>,<SNR>
```

El ESP32 comprueba la cabecera versión 1 y su longitud, usa el ID para conservar y confirmar la cola, y pasa a hex el paquete con RSSI y SNR. La página interpreta el contenido igual que la app. Véase `../README-INTEGRACION.md` para declarar los campos.

Ejemplo real: `MSG,11010F3E9A110001FFFFFFFF6B05B77A1802330202 3F01F5433F9BD61FF4F5…,-119,-4.4` (sin espacios).

- Las líneas `RCV,ACK,<id>` y `RCV,DONE,<id>` confirman que el teléfono guardó el estado; otras líneas (arranque o depuración) se muestran en el Registro técnico.
- Cuando un rescatista confirma, la laptop manda por el mismo cable:

```
ACK,<id>
```

`id` son 12 caracteres hex: origen (8) + secuencia (4), por ejemplo `ACK,0F3E9A110001`. Para atendido se envía `DONE,<id>`. El Nodo B reenvía ambos por LoRa. Una vez guardado el estado, el teléfono devuelve `RCV,ACK,<id>` o `RCV,DONE,<id>` por Nodo A y LoRa; Nodo B lo imprime por USB.

El servidor guarda y reintenta los estados sin recibo cada 10 segundos, uno a la vez. Si el caso avanza mientras falta el recibo, se reintenta solo el estado más reciente. Al actualizar, los casos antiguos en camino o atendidos se consideran sin confirmar. Requiere los sketches actuales de `MALLASOS/firmware` en ambos nodos y la APK actualizada; el recibo no confirma la llegada física de ayuda.

Carga el firmware actualizado de Nodo B para enviar por USB inmediatamente los eventos recién recibidos. Nodo B guarda hasta 32 eventos pendientes en memoria no volátil (la capacidad real depende del espacio flash). Necesita alimentación independiente para recibir mientras la computadora está apagada. Repite por USB los SOS y estados pendientes por turnos hasta que el servidor los guarde y responda `SAVED,M<id>`, `SAVED,A<id>` o `SAVED,D<id>`. El rescatista puede enviar cambios como `UPD,ACK,<id>` y `UPD,DONE,<id>` a través de Nodo B. El ESP32 no sirve la página: para verla debe arrancarse el servidor de la laptop.

### Esqueleto histórico del Nodo B (Arduino, **no usar para el protocolo bidireccional**)

Va en dos núcleos, como propuso el electrónico: el núcleo 0 escucha LoRa y el núcleo 1 maneja el cable. Así no se pierden paquetes mientras se escribe por el serial.

```cpp
#include <SPI.h>
#include <LoRa.h>                       // librería "LoRa" de Sandeep Mistry (SX1276/SX1278)

struct Linea { char texto[600]; };
QueueHandle_t haciaCable;               // paquetes LoRa ya convertidos a "MSG,..."
QueueHandle_t haciaLoRa;                // ACK que llegan por el cable

void tareaLoRa(void *) {                // núcleo 0: es el ÚNICO que toca el módulo LoRa
  Linea l;
  for (;;) {
    int n = LoRa.parsePacket();
    if (n > 0) {
      int i = sprintf(l.texto, "MSG,");
      while (LoRa.available() && i < 560) i += sprintf(l.texto + i, "%02X", LoRa.read());
      sprintf(l.texto + i, ",%d,%.1f", LoRa.packetRssi(), LoRa.packetSnr());
      xQueueSend(haciaCable, &l, 0);
    }
    if (xQueueReceive(haciaLoRa, &l, 0)) {   // reenviar el ACK por LoRa
      LoRa.beginPacket(); LoRa.print(l.texto); LoRa.endPacket();
    }
    vTaskDelay(1);
  }
}

void setup() {
  Serial.begin(115200);
  LoRa.setPins(5, 14, 2);               // CS, RESET, DIO0: ajustar al cableado
  LoRa.begin(433E6);                    // 433E6 para SX1278; 915E6 para SX1276
  LoRa.setSpreadingFactor(9);
  haciaCable = xQueueCreate(10, sizeof(Linea));
  haciaLoRa = xQueueCreate(5, sizeof(Linea));
  xTaskCreatePinnedToCore(tareaLoRa, "lora", 8192, NULL, 2, NULL, 0);
}

void loop() {                           // núcleo 1: solo el cable USB
  Linea l;
  if (xQueueReceive(haciaCable, &l, 0)) Serial.println(l.texto);
  if (Serial.available()) {
    String s = Serial.readStringUntil('\n');
    s.trim();
    if (s.startsWith("ACK,")) { strncpy(l.texto, s.c_str(), sizeof(l.texto) - 1); l.texto[sizeof(l.texto) - 1] = 0; xQueueSend(haciaLoRa, &l, 0); }
  }
}
```

## MQTT (para la parte de redes)

El servidor tiene un **broker MQTT local** (Aedes). Las pantallas se conectan por **MQTT sobre WebSocket** (`ws://<ip>:8080/mqtt`); también hay **MQTT por TCP** en el puerto `1883`.

| Tema | Publica | Contenido |
| --- | --- | --- |
| `mallasos/sos` | servidor | Cada SOS nuevo (**QoS 1**) |
| `mallasos/historial` | servidor | Lista completa, **retenida**: la recibe cualquier pantalla al conectarse |
| `mallasos/provisionales` | servidor | SOS y chats recibidos aún sin guardar, retenidos mientras funciona el servidor |
| `mallasos/ack` | pantallas | "Vamos en camino" → el servidor manda `ACK,<id>` al ESP32 |
| `mallasos/atendido` | pantallas | Cierra un SOS y encola `DONE,<id>` para el teléfono |
| `mallasos/chat` | pantallas | Mensaje del hospital para un SOS, con ID de solicitud |
| `mallasos/estado` | servidor | Conexión con el Nodo B (puerto COM), retenido |
| `mallasos/puertos` | servidor | Puertos COM disponibles, retenido |
| `mallasos/control` | pantallas | Pedir conectar a un puerto o desconectar |
| `mallasos/registro` | servidor | Lo que entra y sale por el cable (QoS 0) |

**Si una pantalla se desconecta, recupera los SOS:** cada pestaña conserva su propio `clientId` durante la sesión y el servidor publica el historial retenido al reconiciar o reconectar.

## Estructura

```
dashboard-sos/
├── iniciar.bat                 doble clic para arrancar
├── server.js                   puerto COM + broker MQTT + servidor web
├── mensaje.js                  formato binario MALLA-SOS (igual al codec de la app de Iker)
├── public/                     la página: index.html, app.js, styles.css, tipos.js
├── pruebas/mensaje.test.js     npm test (con una trama real armada por la app)
└── datos/historial.json        se crea solo
```

## Pendiente

- Validar las nuevas respuestas y recibos con ambos ESP32 y el teléfono físicos.
- Validar el chat por LoRa y Wi-Fi Direct con al menos dos teléfonos. No hay cifrado ni autenticación.
- La gravedad de cada tipo (Atrapado, Médico, Incendio = crítica; Herido = alta; Otro = media) es provisional: se cambia en `public/tipos.js`.
- El estado de la central no se propaga entre teléfonos por Wi-Fi Direct.
