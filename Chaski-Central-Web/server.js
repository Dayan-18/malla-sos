// MALLA-SOS · Central de rescatistas (Nodo B)
//
// Qué hace este programa, todo en la laptop de la central y SIN internet:
//   1. Lee lo que el ESP32 (Nodo B) recibe por LoRa y manda por el cable USB (puerto COM).
//   2. Tiene un broker MQTT local (Aedes) y publica cada SOS en el tema "mallasos/sos".
//   3. Sirve la página del dashboard para las pantallas de la red local.
//   4. Cuando un rescatista pulsa "Vamos en camino", manda la confirmación (ACK) al ESP32.
//
// El puerto COM se elige desde la página (botón "Nodo B"). También se puede arrancar con:
//   npm start                      -> si hay un solo ESP32 conectado, lo usa; si no, se elige en la página
//   npm start -- --puerto COM5     -> usa ese puerto

import { createServer as createTcpServer } from 'node:net'
import { createServer as createHttpServer } from 'node:http'
import { readFile, writeFile, mkdir, rename } from 'node:fs/promises'
import { existsSync } from 'node:fs'
import { networkInterfaces } from 'node:os'
import { join, extname, dirname } from 'node:path'
import { fileURLToPath } from 'node:url'
import { Aedes } from 'aedes'
import { WebSocketServer, createWebSocketStream } from 'ws'
import { SerialPort, ReadlineParser } from 'serialport'
import { leerLineaMsg, crearChatHospital, MAX_CHAT_BYTES, MensajeInvalido } from './mensaje.js'
import { aplicarEstadoRemoto, cambiarEstado, registrarRecepcion, respuestasPendientes } from './estado-radio.js'
import { ordenarPublicaciones } from './publicaciones.js'

const AQUI = dirname(fileURLToPath(import.meta.url))
const args = process.argv.slice(2)
const opcion = (nombre) => {
  const i = args.indexOf(nombre)
  return i >= 0 ? args[i + 1] : undefined
}

const PUERTO_HTTP = Number(opcion('--http') ?? 8080) // dashboard + MQTT por WebSocket (/mqtt)
const PUERTO_MQTT = Number(opcion('--mqtt') ?? 1883) // MQTT normal (TCP)
const BAUDIOS = Number(opcion('--baudios') ?? 115200)
const ARCHIVO_HISTORIAL = join(AQUI, 'datos', 'historial.json')

const TEMA = {
  sos: 'mallasos/sos', // cada SOS nuevo (QoS 1)
  historial: 'mallasos/historial', // lista completa, retenida
  provisionales: 'mallasos/provisionales', // recibidos pero aún no guardados
  ack: 'mallasos/ack', // las pantallas avisan "vamos en camino"
  atendido: 'mallasos/atendido', // las pantallas cierran un SOS ya atendido
  chat: 'mallasos/chat', // mensaje del hospital para un caso
  estado: 'mallasos/estado', // conexión con el Nodo B, retenido
  puertos: 'mallasos/puertos', // puertos COM disponibles, retenido
  control: 'mallasos/control', // la página pide conectar o desconectar
  registro: 'mallasos/registro' // lo que entra y sale por el cable, tal cual
}

// ---------------------------------------------------------------- historial
let historial = []
if (existsSync(ARCHIVO_HISTORIAL)) {
  try {
    historial = JSON.parse(await readFile(ARCHIVO_HISTORIAL, 'utf8'))
    if (!Array.isArray(historial)) throw new Error('el historial no es una lista')
  } catch (e) {
    throw new Error(`No se pudo leer datos/historial.json; no se modificará: ${e.message}`)
  }
  for (const sos of historial) {
    if (sos.radioComando === undefined && (sos.estado === 'en_camino' || sos.estado === 'atendido')) {
      sos.radioComando = sos.estado === 'atendido' ? 'DONE' : 'ACK'
      sos.radioConfirmado = false
    }
  }
}

async function guardarHistorial () {
  await mkdir(dirname(ARCHIVO_HISTORIAL), { recursive: true })
  const temporal = ARCHIVO_HISTORIAL + '.tmp'
  await writeFile(temporal, JSON.stringify(historial, null, 2))
  await rename(temporal, ARCHIVO_HISTORIAL)
}

await guardarHistorial()

async function persistirCambio (cambio) {
  const anterior = historial
  historial = historial.map((s) => ({ ...s }))
  try {
    if (!cambio()) {
      historial = anterior
      return false
    }
    await guardarHistorial()
    return true
  } catch (e) {
    historial = anterior
    throw e
  }
}

let operaciones = Promise.resolve()
function encolar (operacion) {
  operaciones = operaciones.then(operacion).catch((e) => {
    registrar('error', `No se pudo procesar o guardar el estado: ${e.message}`)
    publicarEstado({ error: `Error de la central: ${e.message}` })
  })
}

// ---------------------------------------------------------------- broker MQTT
const broker = await Aedes.createBroker()
ordenarPublicaciones(broker)
const provisionales = new Map()
const guardados = new Set(historial.flatMap((s) => [
  s.id,
  ...(s.chat ?? []).map((m) => m.id)
]))

function publicar (topic, datos, { qos = 1, retain = false } = {}) {
  broker.publish({ topic, payload: Buffer.from(JSON.stringify(datos)), qos, retain }, (error) => {
    if (error) console.error(`[MQTT] No se pudo publicar ${topic}: ${error.message}`)
  })
}

const publicarHistorial = () => publicar(TEMA.historial, historial, { retain: true })
const publicarProvisionales = () => publicar(TEMA.provisionales, [...provisionales.values()], { retain: true })

function sosDesdeMensaje (m) {
  const { cabecera, sos } = m
  return {
    id: cabecera.id,
    emergencia: sos.emergencia,
    personas: sos.personas,
    ubicacion: sos.ubicacion,
    lat: sos.lat,
    lon: sos.lon,
    texto: sos.texto,
    bateria: sos.bateria,
    saltosRestantes: cabecera.saltosRestantes,
    rssi: m.rssi,
    snr: m.snr,
    creado: cabecera.marcaTiempo * 1000,
    recibido: Date.now(),
    estado: 'pendiente'
  }
}

function anunciarRecepcion (linea) {
  if (!linea.trim().toUpperCase().startsWith('MSG,')) return
  let m
  try {
    m = leerLineaMsg(linea.trim())
  } catch (e) {
    if (e instanceof MensajeInvalido) return
    throw e
  }
  const id = m.cabecera.id
  if (guardados.has(id)) return
  if (!provisionales.has(id)) {
    if (m.sos) {
      provisionales.set(id, { tipo: 'sos', sos: sosDesdeMensaje(m) })
    } else if (m.chat) {
      provisionales.set(id, {
        tipo: 'chat',
        caso: m.chat.caso,
        chat: {
          id, autor: 'telefono', texto: m.chat.texto,
          creado: m.cabecera.marcaTiempo * 1000, recibido: Date.now()
        }
      })
    }
  }
  if (provisionales.has(id)) publicarProvisionales()
}

function confirmarGuardado (id) {
  guardados.add(id)
  if (provisionales.delete(id)) publicarProvisionales()
}

function registrar (dir, texto) {
  // dir: "entra" (del ESP32), "sale" (al ESP32), "info", "error"
  publicar(TEMA.registro, { t: Date.now(), dir, texto }, { qos: 0 })
  if (dir === 'error') console.warn(`[!] ${texto}`)
}

broker.on('client', (c) => console.log(`[MQTT] pantalla conectada: ${c.id}`))
broker.on('clientDisconnect', (c) => console.log(`[MQTT] pantalla desconectada: ${c.id}`))

broker.on('publish', (packet, client) => {
  if (!client) return // ignorar lo que publica el propio servidor
  let datos
  try {
    datos = JSON.parse(packet.payload.toString())
  } catch {
    return
  }
  if (!datos || typeof datos !== 'object') return
  if (packet.topic === TEMA.ack) encolar(() => recibirAck(datos, client))
  else if (packet.topic === TEMA.atendido) encolar(() => recibirAtendido(datos))
  else if (packet.topic === TEMA.chat) encolar(() => recibirChatHospital(datos))
  else if (packet.topic === TEMA.control) encolar(() => recibirControl(datos))
})

// Una pantalla pulsó "Vamos en camino": { id, por }
async function recibirAck (ack, client) {
  const changed = await persistirCambio(() => cambiarEstado(
    historial.find((s) => s.id === ack.id), 'en_camino', String(ack.por ?? client.id).slice(0, 40), Date.now()
  ))
  if (!changed) return
  const sos = historial.find((s) => s.id === ack.id)
  console.log(`[ACK] ${sos.id} -> en camino (${sos.atendidoPor})`)
  publicarHistorial()
  await enviarPendiente()
}

// Una pantalla marcó el SOS como atendido: { id }.
async function recibirAtendido ({ id }) {
  if (!await persistirCambio(() => cambiarEstado(historial.find((s) => s.id === id), 'atendido', '', Date.now()))) return
  publicarHistorial()
  await enviarPendiente()
}

async function recibirChatHospital ({ id, texto, solicitud }) {
  if (typeof texto !== 'string' || typeof solicitud !== 'string' ||
      !/^[0-9a-f-]{36}$/i.test(solicitud) || Buffer.byteLength(texto.trim(), 'utf8') < 1 ||
      Buffer.byteLength(texto.trim(), 'utf8') > MAX_CHAT_BYTES) {
    throw new Error('Mensaje de chat inválido o demasiado largo')
  }
  const sos = historial.find((s) => s.id === id)
  if (!sos) throw new Error('El SOS del chat no existe')
  if ((sos.chat ?? []).some((m) => m.solicitud === solicitud)) {
    publicarHistorial()
    return
  }
  const sequences = historial.flatMap((s) => s.chat ?? [])
    .filter((m) => m.autor === 'hospital' && /^00000000[0-9A-F]{4}$/.test(m.id))
    .map((m) => Number.parseInt(m.id.slice(8), 16))
  const seq = sequences.reduce((max, value) => Math.max(max, value), -1) + 1
  if (seq > 65535) throw new Error('Se agotaron los identificadores de chat del hospital')
  const ahora = Date.now()
  const trama = crearChatHospital(sos.id, seq, texto.trim(), ahora)
  await persistirCambio(() => {
    const target = historial.find((s) => s.id === id)
    target.chat = [...(target.chat ?? []), {
      id: `00000000${seq.toString(16).toUpperCase().padStart(4, '0')}`,
      autor: 'hospital', texto: texto.trim(), creado: ahora, solicitud,
      trama: trama.toString('hex').toUpperCase(), confirmado: false
    }]
    return true
  })
  publicarHistorial()
  await enviarPendiente()
}

// La página eligió un puerto: { accion: "conectar", puerto } | { accion: "desconectar" }
async function recibirControl (c) {
  if (c.accion === 'conectar' && typeof c.puerto === 'string') await conectarSerial(c.puerto)
  else if (c.accion === 'desconectar') await detenerFuente()
}

// ---------------------------------------------------------------- llegada de mensajes
// Protocolo con el ESP32 (una línea por mensaje, 115200 baudios):
//   MSG,<bytes del paquete LoRa en hex>,<RSSI>,<SNR>   el mensaje MALLA-SOS tal cual llegó por LoRa
//   cualquier otra línea                                depuración del ESP32 (se muestra y se ignora)
async function recibirLinea (linea) {
  linea = linea.trim()
  if (!linea) return
  registrar('entra', linea)
  const receipt = /^RCVCHAT,([0-9A-F]{12})$/.exec(linea)
  if (receipt) {
    const id = receipt[1]
    if (await persistirCambio(() => {
      const sos = historial.find((s) => (s.chat ?? []).some((m) => m.id === id && m.autor === 'hospital' && !m.confirmado))
      if (!sos) return false
      sos.chat = sos.chat.map((m) => m.id === id ? { ...m, confirmado: true } : m)
      return true
    })) publicarHistorial()
    return
  }
  if (linea.startsWith('RCV,')) {
    if (await persistirCambio(() => registrarRecepcion(historial, linea))) {
      publicarHistorial()
      registrar('info', `Teléfono confirmó ${linea.substring(4)}`)
    }
    return
  }
  const update = /^UPD,(ACK|DONE),([0-9A-F]{12})$/.exec(linea)
  if (update) {
    const [, command, id] = update
    const existing = historial.find((s) => s.id === id)
    if (!existing) {
      registrar('info', `Estado ${id} en espera del SOS`)
      return
    }
    const changed = await persistirCambio(() => aplicarEstadoRemoto(
      historial.find((s) => s.id === id), command, Date.now()
    ))
    if (changed) publicarHistorial()
    await confirmarAlmacenamiento(`${command === 'ACK' ? 'A' : 'D'}${id}`)
    await enviarPendiente()
    return
  }
  if (!linea.toUpperCase().startsWith('MSG,')) return // depuración / arranque del ESP32

  let m
  try {
    m = leerLineaMsg(linea)
  } catch (e) {
    registrar('error', `Mensaje inválido: ${e.message}`)
    return
  }
  if (m.chat) {
    const sos = historial.find((s) => s.id === m.chat.caso)
    if (!sos) {
      registrar('info', `Chat ${m.cabecera.id} en espera del SOS ${m.chat.caso}`)
      return
    }
    if (!(sos.chat ?? []).some((c) => c.id === m.cabecera.id)) {
      await persistirCambio(() => {
        const target = historial.find((s) => s.id === m.chat.caso)
        target.chat = [...(target.chat ?? []), {
          id: m.cabecera.id, autor: 'telefono', texto: m.chat.texto,
          creado: m.cabecera.marcaTiempo * 1000, recibido: Date.now()
        }]
        return true
      })
      publicarHistorial()
    }
    confirmarGuardado(m.cabecera.id)
    await confirmarAlmacenamiento(`M${m.cabecera.id}`)
    return
  }
  if (!m.sos) {
    registrar('info', `Mensaje ${m.cabecera.tipo} recibido (no es SOS)`)
    return
  }

  // Identificador único = origen + secuencia, igual que en la app MALLA-SOS.
  const { cabecera, sos } = m
  if (historial.some((s) => s.id === cabecera.id)) {
    registrar('info', `SOS ${cabecera.id} repetido: descartado`)
    confirmarGuardado(cabecera.id)
    await confirmarAlmacenamiento(`M${cabecera.id}`)
    return
  }

  const nuevo = provisionales.get(cabecera.id)?.sos ?? sosDesdeMensaje(m)
  await persistirCambio(() => {
    historial.unshift(nuevo)
    return true
  })
  console.log(`[SOS] ${nuevo.id} tipo=${nuevo.emergencia} personas=${nuevo.personas} "${nuevo.ubicacion}"`)
  publicar(TEMA.sos, nuevo) // tiempo real, QoS 1
  publicarHistorial() // para pantallas que se conecten después
  confirmarGuardado(nuevo.id)
  await confirmarAlmacenamiento(`M${nuevo.id}`)
}

// ---------------------------------------------------------------- ESP32 por cable USB
let fuente = null // { tipo: "serial", puerto, escribir(), cerrar() }

async function confirmarAlmacenamiento (key) {
  if (!fuente) return
  try {
    await fuente.escribir(`SAVED,${key}`)
    registrar('sale', `SAVED,${key}`)
  } catch (e) {
    registrar('error', `No se pudo confirmar ${key} a Nodo B: ${e.message}`)
  }
}

function publicarEstado (extra = {}) {
  publicar(TEMA.estado, {
    fuente: fuente?.tipo ?? 'ninguna',
    puerto: fuente?.puerto ?? null,
    conectado: fuente !== null,
    ...extra
  }, { retain: true })
}

// Respuestas hacia Nodo B (ACK/DONE/chat): lo nuevo sale al instante; lo que el teléfono aún no
// confirmó se reintenta cada REINTENTO_MS, de uno en uno (LoRa es half-duplex).
const REINTENTO_MS = 5000
const ultimoEnvio = new Map() // texto -> instante del último envío
async function enviarPendiente () {
  if (!fuente) return
  const pendientes = [
    ...respuestasPendientes(historial).map((s) => `${s.radioComando},${s.id}`),
    ...historial.flatMap((s) => (s.chat ?? [])
      .filter((m) => m.autor === 'hospital' && !m.confirmado)
      .map((m) => `CHT,${m.trama}`))
  ]
  for (const texto of [...ultimoEnvio.keys()]) if (!pendientes.includes(texto)) ultimoEnvio.delete(texto)
  if (!pendientes.length) return
  const ahora = Date.now()
  const texto = pendientes
    .filter((t) => ahora - (ultimoEnvio.get(t) ?? 0) >= REINTENTO_MS)
    .sort((a, b) => (ultimoEnvio.get(a) ?? 0) - (ultimoEnvio.get(b) ?? 0))[0]
  if (!texto) return
  ultimoEnvio.set(texto, ahora)
  try {
    await fuente.escribir(texto)
    registrar('sale', texto)
  } catch (e) {
    ultimoEnvio.delete(texto)
    registrar('error', `No se pudo enviar ${texto}: ${e.message}`)
  }
}
setInterval(() => encolar(enviarPendiente), 1500)

async function detenerFuente () {
  if (!fuente) return
  const anterior = fuente
  fuente = null
  await anterior.cerrar()
  registrar('info', `Puerto ${anterior.puerto} cerrado`)
  publicarEstado()
}

async function conectarSerial (ruta) {
  await detenerFuente()
  const puerto = new SerialPort({ path: ruta, baudRate: BAUDIOS, autoOpen: false })
  try {
    await new Promise((resolve, reject) => puerto.open((e) => (e ? reject(e) : resolve())))
  } catch (e) {
    registrar('error', `No se pudo abrir ${ruta}: ${e.message}`)
    publicarEstado({ error: `No se pudo abrir ${ruta}. ¿Está ocupado por otro programa (Arduino IDE)?` })
    return
  }
  puerto.pipe(new ReadlineParser({ delimiter: '\n' })).on('data', (linea) => {
    anunciarRecepcion(linea)
    encolar(() => recibirLinea(linea))
  })
  puerto.on('close', () => {
    if (fuente?.puerto === ruta) {
      fuente = null
      registrar('error', `Se desconectó el ESP32 (${ruta})`)
      publicarEstado({ error: 'Se desconectó el cable del ESP32' })
    }
  })
  puerto.on('error', (e) => registrar('error', `${ruta}: ${e.message}`))

  fuente = {
    tipo: 'serial',
    puerto: ruta,
    escribir: (t) => new Promise((resolve, reject) => {
      puerto.write(t + '\n', (e) => {
        if (e) return reject(e)
        puerto.drain((error) => error ? reject(error) : resolve())
      })
    }),
    cerrar: () => new Promise((resolve) => (puerto.isOpen ? puerto.close(() => resolve()) : resolve()))
  }
  console.log(`[USB] ESP32 conectado en ${ruta} a ${BAUDIOS} baudios`)
  registrar('info', `Conectado a ${ruta} (${BAUDIOS} baudios)`)
  publicarEstado()
  await enviarPendiente()
}

// ---------------------------------------------------------------- lista de puertos COM
// 303A = Espressif (USB nativo); 10C4 = CP210x; 1A86 = CH340  (chips USB típicos de los ESP32)
const ES_ESP32 = ['303a', '10c4', '1a86']
let ultimaLista = ''

async function listarPuertos () {
  let puertos = []
  try {
    puertos = (await SerialPort.list()).map((p) => ({
      ruta: p.path,
      descripcion: p.friendlyName ?? p.manufacturer ?? '',
      esEsp32: ES_ESP32.includes(p.vendorId?.toLowerCase())
    }))
  } catch (e) {
    registrar('error', `No se pudo listar los puertos: ${e.message}`)
  }
  const texto = JSON.stringify(puertos)
  if (texto !== ultimaLista) {
    ultimaLista = texto
    publicar(TEMA.puertos, puertos, { retain: true })
  }
  return puertos
}
setInterval(listarPuertos, 3000) // así la página ve cuando se enchufa o desenchufa el ESP32

// ---------------------------------------------------------------- servidor web (dashboard)
const TIPOS = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8', '.svg': 'image/svg+xml', '.png': 'image/png' }
const RUTAS_FIJAS = { '/vendor/mqtt.min.js': join(AQUI, 'node_modules', 'mqtt', 'dist', 'mqtt.min.js') }

const http = createHttpServer(async (req, res) => {
  const ruta = decodeURIComponent(new URL(req.url, 'http://x').pathname)
  const archivo = RUTAS_FIJAS[ruta] ?? join(AQUI, 'public', ruta === '/' ? 'index.html' : ruta)
  if (!RUTAS_FIJAS[ruta] && !archivo.startsWith(join(AQUI, 'public'))) {
    res.writeHead(403).end()
    return
  }
  try {
    const contenido = await readFile(archivo)
    res.writeHead(200, { 'Content-Type': TIPOS[extname(archivo)] ?? 'application/octet-stream' })
    res.end(contenido)
  } catch {
    res.writeHead(404).end('No encontrado')
  }
})

// MQTT por WebSocket para los navegadores (ws://<ip>:8080/mqtt)
const wss = new WebSocketServer({ server: http, path: '/mqtt' })
wss.on('connection', (ws, req) => broker.handle(createWebSocketStream(ws), req))

// MQTT normal por TCP (para herramientas como MQTT Explorer)
createTcpServer(broker.handle).listen(PUERTO_MQTT)

http.listen(PUERTO_HTTP, async () => {
  const ips = Object.values(networkInterfaces()).flat()
    .filter((i) => i && i.family === 'IPv4' && !i.internal).map((i) => i.address)
  console.log('\n=== MALLA-SOS · Central de rescatistas ===')
  console.log(`Dashboard en esta laptop:    http://localhost:${PUERTO_HTTP}`)
  for (const ip of ips) console.log(`Otras pantallas (misma red): http://${ip}:${PUERTO_HTTP}`)
  console.log(`Broker MQTT: tcp://localhost:${PUERTO_MQTT}  y  ws://localhost:${PUERTO_HTTP}/mqtt`)
  console.log(`SOS en historial: ${historial.length}\n`)
  publicarHistorial()
  publicarProvisionales()
  publicarEstado()

  const puertos = await listarPuertos()
  if (opcion('--puerto')) {
    await conectarSerial(opcion('--puerto'))
  } else {
    const esp = puertos.filter((p) => p.esEsp32)
    if (esp.length === 1) await conectarSerial(esp[0].ruta)
    else console.log('Elige el puerto COM del ESP32 en la página (botón "Nodo B").')
  }
})
