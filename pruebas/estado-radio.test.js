import { test } from 'node:test'
import assert from 'node:assert/strict'
import { aplicarEstadoRemoto, cambiarEstado, registrarRecepcion, respuestasPendientes } from '../estado-radio.js'

test('avanza de pendiente a en camino y atendido, y espera el recibo correcto', () => {
  const sos = { id: '0F3E9A110001', estado: 'pendiente' }
  assert.equal(cambiarEstado(sos, 'atendido', '', 1), false)
  assert.equal(cambiarEstado(sos, 'en_camino', 'Equipo 1', 2), true)
  assert.equal(sos.radioComando, 'ACK')
  assert.deepEqual(respuestasPendientes([sos]), [sos])
  assert.equal(registrarRecepcion([sos], 'RCV,DONE,0F3E9A110001'), false)
  assert.equal(registrarRecepcion([sos], 'RCV,ACK,0F3E9A110001'), true)
  assert.deepEqual(respuestasPendientes([sos]), [])
  assert.equal(cambiarEstado(sos, 'atendido', '', 3), true)
  assert.equal(sos.radioComando, 'DONE')
  assert.equal(registrarRecepcion([sos], 'RCV,ACK,0F3E9A110001'), false)
  assert.equal(registrarRecepcion([sos], 'RCV,DONE,0F3E9A110001'), true)
  assert.equal(cambiarEstado(sos, 'en_camino', '', 4), false)
})

test('rechaza recibos y mensajes con identificadores inválidos', () => {
  const sos = { id: 'ABCD', estado: 'pendiente' }
  assert.equal(cambiarEstado(sos, 'en_camino', 'Equipo', 1), false)
  assert.equal(registrarRecepcion([sos], 'RCV,ACK,ABCD'), false)
  assert.equal(registrarRecepcion([], 'RCV,ACK,0F3E9A110001,extra'), false)
})

test('el rescatista puede cerrar un SOS y un mensaje anterior no hace retroceder su estado', () => {
  const sos = { id: '0F3E9A110001', estado: 'pendiente' }
  assert.equal(aplicarEstadoRemoto(sos, 'DONE', 10), true)
  assert.equal(sos.estado, 'atendido')
  assert.equal(sos.radioComando, 'DONE')
  assert.equal(registrarRecepcion([sos], 'RCV,DONE,0F3E9A110001'), true)
  assert.equal(aplicarEstadoRemoto(sos, 'ACK', 20), true)
  assert.equal(sos.estado, 'atendido')
  assert.equal(sos.radioComando, 'DONE')
  assert.equal(sos.radioConfirmado, false)
  assert.equal(aplicarEstadoRemoto(sos, 'ACK', 21), false)
})
