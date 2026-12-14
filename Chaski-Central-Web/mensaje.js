// Formato binario del mensaje MALLA-SOS, igual al de la app Android de Iker
// (codec/MessageCodec.kt y codec/PayloadCodec.kt). Todo en big-endian.
//
// Cabecera (19 bytes)
//   0   1  versión (4 bits) + tipo (4 bits)   versión = 1; tipo 1 = SOS
//   1   1  prioridad                          0 control, 1 SOS, 2 normal
//   2   4  ID de origen
//   6   2  número de secuencia                ID único = origen + secuencia
//   8   4  ID de destino                      FFFFFFFF = cualquier puesto
//   12  4  marca de tiempo                    segundos Unix
//   16  1  tiempo de vida (horas)
//   17  1  saltos restantes
//   18  1  longitud del contenido
//
// Contenido de un SOS
//   tipo de emergencia (1) · personas (1) · batería % (1) · flags (1, bit 0 = hay GPS)
//   latitud × 1e7 (int32) · longitud × 1e7 (int32)
//   largo + texto de ubicación (UTF-8, máx. 80) · largo + mensaje (UTF-8, máx. 160)

export const TAM_CABECERA = 19
export const TIPO_MENSAJE = { 1: 'SOS', 2: 'NORMAL', 3: 'ACK_HOP', 4: 'ACK_FINAL', 5: 'HELLO', 6: 'SUMMARY', 7: 'CHAT' }
export const MAX_CHAT_BYTES = 160

export class MensajeInvalido extends Error {}

/** Convierte "MSG,<hex>,<rssi>,<snr>" en un objeto. Lanza MensajeInvalido si algo está mal. */
export function leerLineaMsg (linea) {
  const [, hex = '', rssi, snr] = linea.split(',').map((p) => p.trim())
  if (!/^([0-9a-fA-F]{2})+$/.test(hex)) throw new MensajeInvalido('Hexadecimal inválido')
  const mensaje = decodificar(Buffer.from(hex, 'hex'))
  return {
    ...mensaje,
    rssi: rssi !== undefined && rssi !== '' && !Number.isNaN(Number(rssi)) ? Number(rssi) : null,
    snr: snr !== undefined && snr !== '' && !Number.isNaN(Number(snr)) ? Number(snr) : null
  }
}

export function decodificar (b) {
  if (b.length < TAM_CABECERA) throw new MensajeInvalido('Cabecera incompleta')
  const version = b[0] >> 4
  const tipo = b[0] & 0x0f
  if (version !== 1) throw new MensajeInvalido(`Versión ${version}`)
  if (!TIPO_MENSAJE[tipo]) throw new MensajeInvalido(`Tipo ${tipo}`)
  const largo = b[18]
  if (b.length !== TAM_CABECERA + largo) throw new MensajeInvalido(`Se esperaban ${largo} bytes de contenido`)
  if (b[1] > 2) throw new MensajeInvalido('Prioridad inválida')

  const cabecera = {
    tipo: TIPO_MENSAJE[tipo],
    prioridad: b[1],
    origen: b.readUInt32BE(2),
    seq: b.readUInt16BE(6),
    destino: b.readUInt32BE(8),
    marcaTiempo: b.readUInt32BE(12),
    ttlHoras: b[16],
    saltosRestantes: b[17]
  }
  cabecera.id = hex8(cabecera.origen) + cabecera.seq.toString(16).toUpperCase().padStart(4, '0')
  if (cabecera.tipo === 'CHAT') {
    const p = b.subarray(TAM_CABECERA)
    if (p.length < 8 || p[6] === 0 || p[6] > MAX_CHAT_BYTES || p.length !== 7 + p[6]) {
      throw new MensajeInvalido('Contenido de chat inválido')
    }
    let texto
    try { texto = new TextDecoder('utf-8', { fatal: true }).decode(p.subarray(7)) } catch {
      throw new MensajeInvalido('Texto UTF-8 inválido')
    }
    return { cabecera, chat: { caso: p.subarray(0, 6).toString('hex').toUpperCase(), texto } }
  }
  if (cabecera.tipo !== 'SOS') return { cabecera }

  const p = b.subarray(TAM_CABECERA)
  if (p.length < 14) throw new MensajeInvalido('Contenido truncado')
  let i = 12
  const leerTexto = (max) => {
    const n = p[i++]
    if (n === undefined || n > max || i + n > p.length) throw new MensajeInvalido('Texto truncado')
    const t = p.toString('utf8', i, i + n)
    i += n
    return t
  }
  const hayGps = (p[3] & 1) === 1
  const sos = {
    emergencia: p[0],
    personas: p[1],
    bateria: p[2],
    lat: hayGps ? p.readInt32BE(4) / 1e7 : null,
    lon: hayGps ? p.readInt32BE(8) / 1e7 : null,
    ubicacion: leerTexto(80),
    texto: leerTexto(160)
  }
  return { cabecera, sos }
}

export function crearChatHospital (caso, seq, texto, ahora = Date.now()) {
  const bytes = Buffer.from(texto, 'utf8')
  if (!/^[0-9A-F]{12}$/.test(caso) || !Number.isInteger(seq) || seq < 0 || seq > 65535 ||
      bytes.length < 1 || bytes.length > MAX_CHAT_BYTES) throw new MensajeInvalido('Chat inválido')
  const b = Buffer.alloc(TAM_CABECERA + 7 + bytes.length)
  b[0] = 0x17
  b[1] = 1
  b.writeUInt16BE(seq, 6)
  b.writeUInt32BE(Number.parseInt(caso.slice(0, 8), 16), 8)
  b.writeUInt32BE(Math.floor(ahora / 1000), 12)
  b[16] = 24
  b[17] = 5
  b[18] = 7 + bytes.length
  Buffer.from(caso, 'hex').copy(b, TAM_CABECERA)
  b[TAM_CABECERA + 6] = bytes.length
  bytes.copy(b, TAM_CABECERA + 7)
  return b
}

const hex8 = (n) => (n >>> 0).toString(16).toUpperCase().padStart(8, '0')
