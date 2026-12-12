// Prueba del decodificador con una trama real armada por el codec Kotlin de la app MALLA-SOS.
// Ejecutar:  npm test
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { leerLineaMsg, crearChatHospital } from '../mensaje.js'

const TRAMA_KOTLIN = 'MSG,11010F3E9A110001FFFFFFFF6B05B77A1802330202' +
  '3F01F5433F9BD61FF4F519436F6C6567696F20436F726F6E656C20426F6C6F676E6573690C48617920756E206E69C3B16F,-119,-4.4'

test('lee una trama real generada por la app Android', () => {
  const m = leerLineaMsg(TRAMA_KOTLIN)
  assert.equal(m.cabecera.tipo, 'SOS')
  assert.equal(m.cabecera.id, '0F3E9A110001')
  assert.equal(m.cabecera.saltosRestantes, 2)
  assert.equal(m.sos.emergencia, 2) // Atrapado
  assert.equal(m.sos.personas, 2)
  assert.equal(m.sos.ubicacion, 'Colegio Coronel Bolognesi')
  assert.equal(m.sos.texto, 'Hay un niño')
  assert.ok(Math.abs(m.sos.lat - -18.0142181) < 1e-6)
  assert.equal(m.rssi, -119)
  assert.equal(m.snr, -4.4)
})

test('rechaza tramas rotas', () => {
  assert.throws(() => leerLineaMsg('MSG,ZZ'))
  assert.throws(() => leerLineaMsg('MSG,1101'))
})

test('chat de hospital conserva caso, destinatario y texto UTF-8', () => {
  const b = crearChatHospital('0F3E9A110001', 12, 'Ayuda para el niño', 1794000000000)
  const m = leerLineaMsg(`MSG,${b.toString('hex')}`)
  assert.equal(m.cabecera.id, '00000000000C')
  assert.equal(m.cabecera.destino, 0x0F3E9A11)
  assert.deepEqual(m.chat, { caso: '0F3E9A110001', texto: 'Ayuda para el niño' })
  assert.throws(() => crearChatHospital('0F3E9A110001', 0, 'á'.repeat(81)))
  b[26] = 0xff
  assert.throws(() => leerLineaMsg(`MSG,${b.toString('hex')}`))
})
