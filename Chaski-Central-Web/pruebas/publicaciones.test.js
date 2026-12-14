import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createServer } from 'node:net'
import { Aedes } from 'aedes'
import mqtt from 'mqtt'
import { ordenarPublicaciones } from '../publicaciones.js'

test('entrega publicaciones retenidas y registros en el orden de emisión', async (t) => {
  const broker = await Aedes.createBroker()
  ordenarPublicaciones(broker)
  const server = createServer(broker.handle)
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
  const client = mqtt.connect(`mqtt://127.0.0.1:${server.address().port}`)
  t.after(async () => {
    client.end(true)
    await new Promise((resolve) => server.close(resolve))
    await broker.close()
  })
  await new Promise((resolve, reject) => {
    client.once('connect', resolve)
    client.once('error', reject)
  })
  const recibidos = []
  const llegada = new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error('Faltan publicaciones MQTT')), 5000)
    client.on('message', (topic, payload) => {
      recibidos.push(`${topic}:${payload}`)
      if (recibidos.length === 20) {
        clearTimeout(timer)
        resolve()
      }
    })
  })
  await new Promise((resolve, reject) => client.subscribe('prueba/#', { qos: 1 }, (error) => error ? reject(error) : resolve()))
  await Promise.all(Array.from({ length: 10 }, (_, i) => [
    new Promise((resolve, reject) => broker.publish({ topic: 'prueba/sos', payload: Buffer.from(String(i)), qos: 1, retain: true }, (error) => error ? reject(error) : resolve())),
    new Promise((resolve, reject) => broker.publish({ topic: 'prueba/registro', payload: Buffer.from(String(i)), qos: 0 }, (error) => error ? reject(error) : resolve()))
  ]).flat())
  await llegada
  assert.deepEqual(recibidos, Array.from({ length: 10 }, (_, i) => [`prueba/sos:${i}`, `prueba/registro:${i}`]).flat())
})
