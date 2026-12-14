// *** VERSION DE PRUEBA: usa la salida RFO del chip en lugar de PA_BOOST. ***
// Si NO mejora el alcance, vuelve a los .ino de MALLASOS/firmware.
// MALLA-SOS Nodo A (v3): puente Bluetooth Classic SPP <-> LoRa, con radio configurable.
// Placa: ESP32 original (WROOM/DevKit). Bluetooth "modo serial" clasico, sin BLE.
//
// El ESP32 NO decide ni guarda mensajes: la cola persistente vive en la app y en el Nodo B.
// Solo pasa Bluetooth -> LoRa y LoRa -> Bluetooth.
//
// PRUEBA DE ALCANCE: boton "Probar enlace LoRa" en la app (Ajustes de pruebas), o PING / PINGN
// en el Monitor Serie. El radio es FIJO (sin ajustes guardados): SF y potencia se cambian
// solo editando las constantes de abajo, y deben ser iguales en Nodo A y Nodo B.
#include <Arduino.h>
#include <BluetoothSerial.h>
#include <SPI.h>
#include <LoRa.h>
#include <Preferences.h>

#if !defined(CONFIG_BT_ENABLED) || !defined(CONFIG_BLUEDROID_ENABLED)
#error "Selecciona una placa ESP32 original con Bluetooth Classic habilitado"
#endif

// ---- Radio FIJO (igual en Nodo A y Nodo B) ----
static constexpr long LORA_FREQUENCY = 915E6;
static constexpr uint8_t LORA_SF = 9;      // 7 rapido/poco alcance ... 10 mas alcance (cambiar en A y B)
static constexpr uint8_t LORA_PWR = 17;    // dBm
static constexpr long LORA_BW = 125000;
// ---- Pines ----
static constexpr int LORA_SS = 5;
static constexpr int LORA_RST = 14;
static constexpr int LORA_DIO0 = 26;

static constexpr int PINGN_COUNT = 10;
static constexpr unsigned long PING_WINDOW_MS = 2000;

BluetoothSerial SerialBT;
String btLine;
String usbLine;

// Estado de las pruebas de ping.
uint32_t pingSeq = 0;
unsigned long pingAt = 0;
bool pingRun = false;       // PINGN en curso
bool pingAwait = false;     // esperando respuesta del ping actual
int pingSent = 0;
int pingOk = 0;
long sumRssiB = 0;
long sumRssiA = 0;
unsigned long nextPingAt = 0;

static bool isHexRun(const String &s, int from, int count) {
  if ((int)s.length() != from + count) return false;
  for (int i = from; i < (int)s.length(); ++i) if (!isxdigit((unsigned char)s[i])) return false;
  return true;
}

// ACK,<12hex> | DONE,<12hex>
static bool validUpdate(const String &line) {
  if (line.startsWith("ACK,")) return isHexRun(line, 4, 12);
  if (line.startsWith("DONE,")) return isHexRun(line, 5, 12);
  return false;
}

// STO,<12hex> | FULL,<12hex>
static bool validNodeResult(const String &line) {
  if (line.startsWith("STO,")) return isHexRun(line, 4, 12);
  if (line.startsWith("FULL,")) return isHexRun(line, 5, 12);
  return false;
}

static bool validChatReceipt(const String &line) {
  return line.startsWith("RCVCHAT,") && isHexRun(line, 8, 12);
}

static bool hexByte(char a, char b, uint8_t &out) {
  auto nibble = [](char c) -> int {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    return -1;
  };
  int hi = nibble(a), lo = nibble(b);
  if (hi < 0 || lo < 0) return false;
  out = (hi << 4) | lo;
  return true;
}

// ---------------------------------------------------------------- radio
static void applyRadio() {
  LoRa.idle();
  LoRa.setSpreadingFactor(LORA_SF);
  LoRa.setTxPower(14, PA_OUTPUT_RFO_PIN);   // PRUEBA: salida RFO (maximo 14 dBm)
  LoRa.receive();
}

static void printCfg() {
  Serial.printf("Radio: %.0f MHz SF%u BW%ld kHz CR4/5 %u dBm (fijo)\n",
                LORA_FREQUENCY / 1E6, (unsigned)LORA_SF, LORA_BW / 1000, (unsigned)LORA_PWR);
}

// Borra cualquier ajuste de radio que haya quedado guardado en la memoria por versiones anteriores.
static void clearStoredRadioCfg() {
  Preferences old;
  if (old.begin("radio", false)) { old.clear(); old.end(); }
}

// ---------------------------------------------------------------- LoRa
static bool sendRaw(const uint8_t *data, size_t len) {
  LoRa.idle();
  LoRa.beginPacket();
  LoRa.write(data, len);
  const bool ok = LoRa.endPacket() == 1;   // bloquea solo lo que dura el aire
  LoRa.receive();
  return ok;
}

static bool sendText(const String &s) {
  return sendRaw((const uint8_t *)s.c_str(), s.length());
}

static void reply(const String &s) {   // a Bluetooth y a USB
  SerialBT.println(s);
  Serial.println(s);
}

static void sendPing() {
  pingSeq++;
  pingAt = millis();
  sendText("PNG," + String(pingSeq));
}

static void startPingTest() {
  pingRun = true;
  pingAwait = false;
  pingSent = 0;
  pingOk = 0;
  sumRssiB = 0;
  sumRssiA = 0;
  nextPingAt = millis();
  Serial.printf("PINGN: %d pings, SF%u, %d dBm\n", PINGN_COUNT, (unsigned)LORA_SF, (int)LORA_PWR);
}

static void finishPingTest() {
  pingRun = false;
  const int avgB = pingOk ? (int)(sumRssiB / pingOk) : 0;
  const int avgA = pingOk ? (int)(sumRssiA / pingOk) : 0;
  // PINGS,<respuestas>,<total>,<RSSI en B>,<RSSI en A>
  reply("PINGS," + String(pingOk) + "," + String(PINGN_COUNT) + "," + String(avgB) + "," + String(avgA));
}

static void handlePingTestTick() {
  if (!pingRun || millis() < nextPingAt) return;
  if (pingSent >= PINGN_COUNT) { finishPingTest(); return; }
  sendPing();
  pingSent++;
  pingAwait = true;
  nextPingAt = millis() + PING_WINDOW_MS;
}

// POG,<seq>,<rssi en B>,<snr en B>
static void handlePong(const String &body, int rssiA, float snrA) {
  const int c1 = body.indexOf(',');
  const int c2 = c1 < 0 ? -1 : body.indexOf(',', c1 + 1);
  if (c1 < 0 || c2 < 0) return;
  const uint32_t seq = (uint32_t)body.substring(0, c1).toInt();
  const int rssiB = body.substring(c1 + 1, c2).toInt();
  const String snrB = body.substring(c2 + 1);
  if (seq != pingSeq) return;                       // respuesta tardia de un ping anterior
  const unsigned long rtt = millis() - pingAt;
  if (pingRun) {
    if (pingAwait) {
      pingOk++;
      sumRssiB += rssiB;
      sumRssiA += rssiA;
      pingAwait = false;
      nextPingAt = millis() + 300;                  // siguiente ping sin esperar toda la ventana
    }
    Serial.printf("  ping %d/%d OK %lu ms | en B: RSSI=%d SNR=%s | en A: RSSI=%d SNR=%.1f\n",
                  pingSent, PINGN_COUNT, rtt, rssiB, snrB.c_str(), rssiA, snrA);
  } else {
    // PONG,<ms>,<rssi B>,<snr B>,<rssi A>,<snr A>
    reply("PONG," + String(rtt) + "," + String(rssiB) + "," + snrB + "," + String(rssiA) + "," + String(snrA, 1));
  }
}

// ---------------------------------------------------------------- Bluetooth
static void handleBluetoothLine(String line) {
  line.trim();
  if (line.length() == 0) return;
  if (line == "PING") { sendPing(); return; }
  if (line == "PINGN") { startPingTest(); return; }

  // Estados SOS y recibos de chat: texto corto tal cual.
  if (((line.startsWith("RCV,") || line.startsWith("SET,")) && validUpdate(line.substring(4))) ||
      validChatReceipt(line)) {
    sendText(line);
    Serial.println("TX " + line);
    return;
  }

  if (!line.startsWith("PKT,")) return;
  const String hex = line.substring(4);
  if (hex.length() < 38 || (hex.length() & 1) || hex.length() > 510) {
    SerialBT.println("ERR,TRAMA_HEX");
    return;
  }
  uint8_t packet[255];
  const size_t length = hex.length() / 2;
  for (size_t i = 0; i < length; ++i) {
    if (!hexByte(hex[i * 2], hex[i * 2 + 1], packet[i])) {
      SerialBT.println("ERR,HEX_INVALIDO");
      return;
    }
  }
  if ((packet[0] >> 4) != 1 || packet[18] != length - 19) {
    SerialBT.println("ERR,CABECERA_V1");
    return;
  }
  if (sendRaw(packet, length)) {
    char id[13];
    snprintf(id, sizeof(id), "%02X%02X%02X%02X%02X%02X",
             packet[2], packet[3], packet[4], packet[5], packet[6], packet[7]);
    SerialBT.printf("TX,%s\n", id);
    Serial.printf("TX LoRa %s (%u bytes)\n", id, (unsigned)length);
  } else {
    SerialBT.println("ERR,LORA_TX");
  }
}

void setup() {
  Serial.begin(115200);
  clearStoredRadioCfg();
  SerialBT.enableSSP(false, false);   // "Just Works": sin PIN
  if (!SerialBT.begin("NODO-A-UPT")) Serial.println("ERROR: no se pudo iniciar Bluetooth SPP");
  LoRa.setPins(LORA_SS, LORA_RST, LORA_DIO0);
  if (!LoRa.begin(LORA_FREQUENCY)) {
    Serial.println("ERROR: LoRa no inicia; revisar SPI, alimentación y antena");
    while (true) delay(1000);
  }
  LoRa.setSignalBandwidth(LORA_BW);
  LoRa.setCodingRate4(5);
  LoRa.enableCrc();
  applyRadio();
  Serial.println("Nodo A listo: SPP NODO-A-UPT + LoRa 915 MHz. Prueba de alcance: PING, PINGN");
  printCfg();
}

void loop() {
  // Bluetooth -> LoRa
  while (SerialBT.available()) {
    const char c = (char)SerialBT.read();
    if (c == '\n') { handleBluetoothLine(btLine); btLine = ""; }
    else if (c != '\r') { if (btLine.length() < 1100) btLine += c; else btLine = ""; }
  }
  // USB (diagnostico y configuracion)
  while (Serial.available()) {
    const char c = (char)Serial.read();
    if (c == '\n') {
      usbLine.trim();
      if (usbLine == "PING") sendPing();
      else if (usbLine == "PINGN") startPingTest();
      usbLine = "";
    } else if (c != '\r' && usbLine.length() < 32) usbLine += c;
  }

  handlePingTestTick();

  // LoRa -> Bluetooth
  const int size = LoRa.parsePacket();
  if (size > 0) {
    const int rssi = LoRa.packetRssi();
    const float snr = LoRa.packetSnr();
    uint8_t packet[255];
    int length = 0;
    while (LoRa.available() && length < (int)sizeof(packet)) packet[length++] = (uint8_t)LoRa.read();
    String text;
    for (int i = 0; i < length && i < 32; ++i) text += (char)packet[i];
    const bool whole = (int)text.length() == length;   // todo el paquete es texto corto
    if (!pingRun) Serial.printf("RX %d bytes RSSI=%d SNR=%.1f\n", length, rssi, snr);

    if (whole && text.startsWith("POG,")) {
      handlePong(text.substring(4), rssi, snr);
    } else if (whole && (validNodeResult(text) || validUpdate(text))) {
      SerialBT.println(text);
      Serial.println(text);
    } else if (length >= 19 && (packet[0] >> 4) == 1 && packet[18] == length - 19) {
      String hex = "CHT,";
      for (int i = 0; i < length; ++i) {
        char b[3];
        snprintf(b, sizeof(b), "%02X", packet[i]);
        hex += b;
      }
      SerialBT.println(hex);
    }
    LoRa.receive();
  }
}
