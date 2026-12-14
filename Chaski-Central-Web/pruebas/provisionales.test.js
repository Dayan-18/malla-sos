import { test } from 'node:test'
import assert from 'node:assert/strict'
import { combinarProvisionales } from '../public/provisionales.js'

test('muestra SOS y chat pendientes aunque el chat haya llegado primero', () => {
  const pendientes = [
    { tipo: 'chat', caso: 'caso-1', chat: { id: 'm1', texto: 'Ayuda' } },
    { tipo: 'sos', sos: { id: 'caso-1', estado: 'pendiente' } }
  ]
  const result = combinarProvisionales([], pendientes)
  assert.equal(result.length, 1)
  assert.equal(result[0].guardadoPendiente, true)
  assert.equal(result[0].chat[0].guardadoPendiente, true)
  assert.equal(result[0].chat[0].texto, 'Ayuda')
})

test('la versión guardada prevalece y no duplica el chat provisional', () => {
  const historial = [{ id: 'caso-1', estado: 'en_camino', chat: [{ id: 'm1', texto: 'Guardado' }] }]
  const pendientes = [
    { tipo: 'sos', sos: { id: 'caso-1', estado: 'pendiente' } },
    { tipo: 'chat', caso: 'caso-1', chat: { id: 'm1', texto: 'Viejo' } },
    { tipo: 'chat', caso: 'caso-1', chat: { id: 'm2', texto: 'Nuevo' } }
  ]
  const result = combinarProvisionales(historial, pendientes)
  assert.equal(result[0].estado, 'en_camino')
  assert.equal(result[0].guardadoPendiente, undefined)
  assert.deepEqual(result[0].chat, [
    { id: 'm1', texto: 'Guardado' },
    { id: 'm2', texto: 'Nuevo', guardadoPendiente: true }
  ])
  assert.equal(historial[0].chat.length, 1)
})
