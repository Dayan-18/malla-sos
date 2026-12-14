// *** VERSION DE PRUEBA: usa la salida RFO del chip en lugar de PA_BOOST. ***
// Si NO mejora el alcance, vuelve a los .ino de MALLASOS/firmware.
// MALLA-SOS Nodo B (v2): LoRa -> USB (dashboard) y estados de la central USB -> LoRa.
//
// Cola persistente (flash) en segundo plano: cada SOS/estado recibido se guarda y se reenvia por USB
// hasta que la central confirme con SAVED,<clave>. Repetidos (mismo ID) no se duplican: se compara
// por clave y se vuelve a responder STO para que el telefono deje de reintentar.
//
// Radio FIJO (sin ajustes guardados): SF y potencia se cambian solo editando las constantes y
// deben ser iguales en Nodo A y Nodo B.
//
// Cambios v2: indice de la cola en RAM (ya no se lee la flash 32 veces por paquete), reenvio por USB
// cada 1 s, comandos de diagnostico CLEARQ / QSTAT, y respuesta a PING (POG) para medir alcance.
#include <Arduino.h>
#include <SPI.h>
#include <LoRa.h>
#include <Preferences.h>

// ---- Radio (IGUAL en Nodo A y Nodo B) ----
static constexpr long LORA_FREQUENCY = 915E6;
static constexpr uint8_t LORA_SF = 9;      // 7 rapido/poco alcance ... 10 mas alcance (cambiar en A y B)
static constexpr uint8_t LORA_PWR = 17;    // dBm
static constexpr long LORA_BW = 125000;
// ---- Pines ----
static constexpr int LORA_SS = 5;
static constexpr int LORA_RST = 14;
static constexpr int LORA_DIO0 = 26;

static constexpr int QUEUE_CAPACITY = 32;
static constexpr unsigned long REPLAY_MS = 1000;

String usbLine;
Preferences queueStore;
unsigned long lastReplay = 0;
int nextSlot = 0;
bool slotUsed[QUEUE_CAPACITY];
String slotKeyCache[QUEUE_CAPACITY];

static bool isHexRun(const String &s, int from, int count) {
  if ((int)s.length() != from + count) return false;
  for (int i = from; i < (int)s.length(); ++i) if (!isxdigit((unsigned char)s[i])) return false;
  return true;
}

static bool validUpdate(const String &line) {
  if (line.startsWith("ACK,")) return isHexRun(line, 4, 12);
  if (line.startsWith("DONE,")) return isHexRun(line, 5, 12);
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

static String slotKey(int slot) {
  char key[5];
  snprintf(key, sizeof(key), "q%02d", slot);
  return String(key);
}

// Una sola lectura de flash al arrancar.
static void loadQueueIndex() {
  for (int i = 0; i < QUEUE_CAPACITY; ++i) {
    slotUsed[i] = false;
    slotKeyCache[i] = "";
    const String k = slotKey(i);
    if (!queueStore.isKey(k.c_str())) continue;
    const String entry = queueStore.getString(k.c_str(), "");
    const int sep = entry.indexOf('|');
    if (sep > 0) { slotUsed[i] = true; slotKeyCache[i] = entry.substring(0, sep); }
  }
}

static int queueCount() {
  int n = 0;
  for (int i = 0; i < QUEUE_CAPACITY; ++i) if (slotUsed[i]) n++;
  return n;
}

static void clearQueue() {
  for (int i = 0; i < QUEUE_CAPACITY; ++i) {
    const String k = slotKey(i);
    if (queueStore.isKey(k.c_str())) queueStore.remove(k.c_str());
    slotUsed[i] = false;
    slotKeyCache[i] = "";
  }
  Serial.println("OK,COLA_VACIADA");
}

// true = ya estaba o se guardo. false = cola llena o flash con error.
static bool enqueue(const String &key, const String &line) {
  int freeSlot = -1;
  for (int i = 0; i < QUEUE_CAPACITY; ++i) {
    if (slotUsed[i]) { if (slotKeyCache[i] == key) return true; }
    else if (freeSlot < 0) freeSlot = i;
  }
  if (freeSlot < 0) return false;
  const String entry = key + "|" + line;
  if (queueStore.putString(slotKey(freeSlot).c_str(), entry) != entry.length()) return false;
  slotUsed[freeSlot] = true;
  slotKeyCache[freeSlot] = key;
  return true;
}

static void removeStored(const String &key) {
  for (int i = 0; i < QUEUE_CAPACITY; ++i) {
    if (slotUsed[i] && slotKeyCache[i] == key) {
      if (!queueStore.remove(slotKey(i).c_str())) Serial.println("ERR,NO_SE_PUDO_BORRAR_COLA");
      slotUsed[i] = false;
      slotKeyCache[i] = "";
      return;
    }
  }
}

// ---- Radio fijo ----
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

static void transmit(const String &line) {
  LoRa.idle();
  LoRa.beginPacket();
  LoRa.print(line);
  LoRa.endPacket();
  LoRa.receive();
}

static void handleUsbLine(String line) {
  line.trim();
  if (line.length() == 0) return;
  if (line == "CLEARQ") { clearQueue(); return; }
  if (line == "QSTAT") { Serial.printf("QSTAT,%d/%d\n", queueCount(), QUEUE_CAPACITY); return; }

  if (line.startsWith("SAVED,")) {
    const String key = line.substring(6);
    if (key.length() == 13 && (key[0] == 'M' || key[0] == 'A' || key[0] == 'D')) removeStored(key);
    else Serial.println("ERR,RECIBO_INVALIDO");
    return;
  }

  if (line.startsWith("CHT,")) {   // respuesta de la central -> LoRa
    const String hex = line.substring(4);
    if (hex.length() < 38 || hex.length() > 510 || (hex.length() & 1)) { Serial.println("ERR,TRAMA_HEX"); return; }
    uint8_t packet[255];
    const size_t length = hex.length() / 2;
    for (size_t i = 0; i < length; ++i) {
      if (!hexByte(hex[i * 2], hex[i * 2 + 1], packet[i])) { Serial.println("ERR,HEX_INVALIDO"); return; }
    }
    if ((packet[0] >> 4) != 1 || packet[18] != length - 19) { Serial.println("ERR,CABECERA_V1"); return; }
    LoRa.idle();
    LoRa.beginPacket();
    LoRa.write(packet, length);
    if (LoRa.endPacket() != 1) Serial.println("ERR,LORA_TX");
    LoRa.receive();
    return;
  }

  if (!validUpdate(line)) { Serial.println("ERR,ESTADO_INVALIDO"); return; }   // ACK/DONE de la central
  transmit(line);
  Serial.println("TX," + line);
}

void setup() {
  Serial.begin(115200);
  Serial.setTimeout(30);
  if (!queueStore.begin("sos-queue", false)) {
    Serial.println("ERROR: no se pudo abrir la cola persistente");
    while (true) delay(1000);
  }
  loadQueueIndex();
  clearStoredRadioCfg();
  LoRa.setPins(LORA_SS, LORA_RST, LORA_DIO0);
  if (!LoRa.begin(LORA_FREQUENCY)) {
    Serial.println("ERROR: LoRa no inicia; revisar SPI, alimentación y antena");
    while (true) delay(1000);
  }
  LoRa.setSignalBandwidth(LORA_BW);
  LoRa.setCodingRate4(5);
  LoRa.enableCrc();
  applyRadio();
  Serial.printf("Nodo B listo: escuchando MALLA-SOS en 915 MHz (cola %d/%d)\n", queueCount(), QUEUE_CAPACITY);
  printCfg();
}

void loop() {
  while (Serial.available()) {
    const char c = (char)Serial.read();
    if (c == '\n') { handleUsbLine(usbLine); usbLine = ""; }
    else if (c != '\r') { if (usbLine.length() < 520) usbLine += c; else usbLine = ""; }
  }

  const int size = LoRa.parsePacket();
  if (size > 0) {
    const int rssi = LoRa.packetRssi();
    const float snr = LoRa.packetSnr();
    uint8_t packet[255];
    int length = 0;
    while (LoRa.available() && length < (int)sizeof(packet)) packet[length++] = (uint8_t)LoRa.read();
    String text;
    for (int i = 0; i < length && i < 32; ++i) text += (char)packet[i];
    const bool whole = (int)text.length() == length;

    if (whole && text.startsWith("PNG,")) {
      transmit("POG," + text.substring(4) + "," + String(rssi) + "," + String(snr, 1));
    } else if (whole && validChatReceipt(text)) {
      Serial.println(text);
    } else if (whole && text.startsWith("RCV,") && validUpdate(text.substring(4))) {
      Serial.println(text);
    } else if (whole && text.startsWith("SET,") && validUpdate(text.substring(4))) {
      const String update = text.substring(4);
      const String id = update.substring(update.indexOf(',') + 1);
      const String key = String(update.startsWith("ACK,") ? "A" : "D") + id;
      Serial.println("UPD," + update);
      if (!enqueue(key, "UPD," + update)) {
        Serial.println("ERR,COLA_LLENA_O_MEMORIA");
        transmit("FULL," + id);
      }
    } else if (length >= 19 && (packet[0] >> 4) == 1 && packet[18] == length - 19) {
      char id[13];
      snprintf(id, sizeof(id), "%02X%02X%02X%02X%02X%02X",
               packet[2], packet[3], packet[4], packet[5], packet[6], packet[7]);
      String msg = "MSG,";
      for (int i = 0; i < length; ++i) {
        char b[3];
        snprintf(b, sizeof(b), "%02X", packet[i]);
        msg += b;
      }
      msg += "," + String(rssi) + "," + String(snr, 1);
      Serial.println(msg);   // la central lo ve de inmediato; la cola lo repite hasta SAVED
      if (enqueue(String("M") + id, msg)) {
        transmit(String("STO,") + id);    // tambien para repetidos: el telefono deja de reintentar
      } else {
        Serial.println("ERR,COLA_LLENA_O_MEMORIA");
        transmit(String("FULL,") + id);
      }
    } else {
      Serial.printf("RX LoRa no-MALLA: %d bytes RSSI=%d SNR=%.1f\n", length, rssi, snr);
    }
    LoRa.receive();
  }

  // Reenvio por USB de lo que la central aun no confirmo (SAVED).
  if (millis() - lastReplay >= REPLAY_MS) {
    lastReplay = millis();
    for (int i = 0; i < QUEUE_CAPACITY; ++i) {
      const int slot = (nextSlot + i) % QUEUE_CAPACITY;
      if (!slotUsed[slot]) continue;
      const String entry = queueStore.getString(slotKey(slot).c_str(), "");
      const int sep = entry.indexOf('|');
      if (sep > 0) {
        Serial.println(entry.substring(sep + 1));
        nextSlot = (slot + 1) % QUEUE_CAPACITY;
        break;
      }
    }
  }
}
