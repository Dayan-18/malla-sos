// Dashboard de la central Chaski.
// Se conecta al broker MQTT local (en la laptop de la central) por WebSocket.
// No usa internet: todo viene del servidor de la red local.

import { TIPOS, GRAVEDAD } from './tipos.js'
import { combinarProvisionales } from './provisionales.js'

const $ = (sel) => document.querySelector(sel)
const CLAVE_CACHE = 'mallasos.historial.v2'
const CLAVE_NOMBRE = 'mallasos.pantalla'
const CLAVE_ID = 'mallasos.clientId'
const CLAVE_SONIDO = 'mallasos.sonido'
const MAX_REGISTRO = 200

// ---------------------------------------------------------------- estado
let historial = leerJSON(CLAVE_CACHE, []) // copia local: si se cae todo, lo último sigue visible
let provisionales = []
let filtro = 'pendiente'
let sonido = localStorage.getItem(CLAVE_SONIDO) !== 'no'
let cliente = null
let puertos = []
let estadoNodo = { fuente: 'ninguna' }
let chatCaso = null
let chatPendiente = null
const registro = [] // líneas del cable USB, la más nueva primero
const conocidos = new Set(historial.map((s) => s.id))
const resaltados = new Map() // id -> hasta cuándo se resalta la tarjeta (SOS recién llegado)

function leerJSON (clave, defecto) {
  try { return JSON.parse(localStorage.getItem(clave)) ?? defecto } catch { return defecto }
}

// ---------------------------------------------------------------- nombre de la pantalla
function nombrePantalla () { return localStorage.getItem(CLAVE_NOMBRE) }

function pedirNombre () {
  const dialogo = $('#dialogo-nombre')
  $('#campo-nombre').value = nombrePantalla() ?? ''
  dialogo.showModal()
  dialogo.addEventListener('close', () => {
    const nombre = $('#campo-nombre').value.trim()
    if (!nombre) return pedirNombre()
    localStorage.setItem(CLAVE_NOMBRE, nombre)
    $('#boton-nombre').textContent = nombre
    prepararAvisos()
    if (!cliente) conectar()
  }, { once: true })
}

// Cada pestaña conserva su propio ID al recargar, sin desconectar otras pestañas.
function clientId () {
  let id = sessionStorage.getItem(CLAVE_ID)
  if (!id) {
    id = 'pantalla-' + Math.random().toString(36).slice(2, 10)
    sessionStorage.setItem(CLAVE_ID, id)
  }
  return id
}

// ---------------------------------------------------------------- MQTT
function conectar () {
  cliente = window.mqtt.connect(`ws://${location.host}/mqtt`, {
    clientId: clientId(),
    clean: false, // sesión persistente
    reconnectPeriod: 2000,
    connectTimeout: 5000
  })

  cliente.on('connect', (connack) => {
    marcarEstado('#estado-mqtt', 'ok', connack.sessionPresent ? 'conectado (sesión recuperada)' : 'conectado')
    cliente.subscribe({
      'mallasos/sos': { qos: 1 },
      'mallasos/historial': { qos: 1 },
      'mallasos/provisionales': { qos: 1 },
      'mallasos/estado': { qos: 1 },
      'mallasos/puertos': { qos: 1 },
      'mallasos/registro': { qos: 0 }
    })
  })
  cliente.on('reconnect', () => marcarEstado('#estado-mqtt', 'espera', 'reconectando…'))
  cliente.on('offline', () => marcarEstado('#estado-mqtt', 'error', 'sin conexión'))
  cliente.on('error', () => marcarEstado('#estado-mqtt', 'error', 'error'))

  cliente.on('message', (topic, payload) => {
    let datos
    try { datos = JSON.parse(payload.toString()) } catch { return }
    if (topic === 'mallasos/sos') recibirSos(datos)
    else if (topic === 'mallasos/historial') recibirHistorial(datos)
    else if (topic === 'mallasos/provisionales') recibirProvisionales(datos)
    else if (topic === 'mallasos/estado') mostrarEstadoNodo(datos)
    else if (topic === 'mallasos/puertos') { puertos = datos; llenarPuertos() }
    else if (topic === 'mallasos/registro') agregarRegistro(datos)
  })
}

function casosVisibles () {
  return combinarProvisionales(historial, provisionales)
}

function recibirProvisionales (lista) {
  if (!Array.isArray(lista)) return
  provisionales = lista
  const nuevos = casosVisibles().filter((s) => !conocidos.has(s.id))
  for (const s of nuevos) conocidos.add(s.id)
  pintar()
  if ($('#dialogo-chat').open) pintarChat()
  if (nuevos.length) avisar(nuevos)
}

function recibirSos (sos) {
  const nuevo = !conocidos.has(sos.id)
  fusionar([sos])
  if (nuevo) avisar([sos])
}

function recibirHistorial (lista) {
  if (!Array.isArray(lista)) return
  const nuevos = lista.filter((s) => !conocidos.has(s.id))
  // El historial del servidor manda (trae los estados "en camino" de otras pantallas).
  historial = lista
  for (const s of lista) conocidos.add(s.id)
  guardarYPintar()
  if (chatPendiente && lista.some((s) => (s.chat ?? []).some((m) => m.solicitud === chatPendiente.solicitud))) {
    if ($('#chat-texto').value.trim() === chatPendiente.texto) $('#chat-texto').value = ''
    chatPendiente = null
    $('#chat-estado').textContent = 'Mensaje guardado en la central; esperando recepción del rescatista.'
  }
  if ($('#dialogo-chat').open) pintarChat()
  if (nuevos.length) avisar(nuevos)
}

function fusionar (lista) {
  for (const s of lista) {
    const i = historial.findIndex((h) => h.id === s.id)
    if (i < 0) historial.unshift(s)
    conocidos.add(s.id)
  }
  guardarYPintar()
}

function confirmar (id) {
  if (!cliente?.connected) return mostrarAviso('Sin conexión con la central: no se pudo confirmar.', 'error')
  cliente.publish('mallasos/ack', JSON.stringify({ id, por: nombrePantalla() }), { qos: 1 })
}

function marcarAtendido (id) {
  if (!cliente?.connected) return mostrarAviso('Sin conexión con la central.', 'error')
  cliente.publish('mallasos/atendido', JSON.stringify({ id }), { qos: 1 })
}

function marcarEstado (sel, clase, texto) {
  const el = $(sel)
  el.className = `pildora ${clase}`
  el.querySelector('span').textContent = texto
}

// ---------------------------------------------------------------- Nodo B: elegir puerto COM
function mostrarEstadoNodo (e) {
  estadoNodo = e
  if (e.fuente === 'serial') marcarEstado('#estado-nodo', 'ok', `USB ${e.puerto}`)
  else marcarEstado('#estado-nodo', 'error', 'elige el puerto COM')
  if (e.error) mostrarAviso(e.error, 'error')
  $('#error-nodo').hidden = !e.error
  $('#error-nodo').textContent = e.error ?? ''
}

function llenarPuertos () {
  const select = $('#campo-puerto')
  const elegido = select.value || estadoNodo.puerto
  select.innerHTML = puertos.length
    ? puertos.map((p) => `<option value="${escapar(p.ruta)}">${escapar(p.ruta)}${p.descripcion ? ' · ' + escapar(p.descripcion) : ''}${p.esEsp32 ? '  (ESP32)' : ''}</option>`).join('')
    : '<option value="">No hay puertos COM: enchufa el ESP32</option>'
  if (elegido && puertos.some((p) => p.ruta === elegido)) select.value = elegido
  else if (puertos.some((p) => p.esEsp32)) select.value = puertos.find((p) => p.esEsp32).ruta
  $('#boton-conectar').disabled = puertos.length === 0
}

function abrirDialogoNodo () {
  llenarPuertos()
  $('#boton-desconectar').hidden = estadoNodo.fuente === 'ninguna'
  $('#dialogo-nodo').showModal()
}

$('#dialogo-nodo').addEventListener('close', () => {
  const accion = $('#dialogo-nodo').returnValue
  if (!cliente?.connected || !['conectar', 'desconectar'].includes(accion)) return
  const pedido = accion === 'conectar' ? { accion, puerto: $('#campo-puerto').value } : { accion }
  cliente.publish('mallasos/control', JSON.stringify(pedido), { qos: 1 })
})

// ---------------------------------------------------------------- registro técnico
function agregarRegistro (r) {
  registro.unshift(r)
  registro.length = Math.min(registro.length, MAX_REGISTRO)
  if (filtro === 'registro') pintarRegistro()
}

function pintarRegistro () {
  const flecha = { entra: '←', sale: '→', info: '·', error: '!' }
  $('#registro-lineas').innerHTML = registro.length
    ? registro.map((r) => `<li class="${r.dir}"><time>${horaSeg(r.t)}</time><span>${flecha[r.dir] ?? '·'}</span><code>${escapar(r.texto)}</code></li>`).join('')
    : '<li class="info"><code>Todavía no hay tráfico.</code></li>'
}

// ---------------------------------------------------------------- avisos (sonido + notificación)
let audio = null

function prepararAvisos () {
  audio ??= new AudioContext() // se crea tras un clic, como exige el navegador
  if ('Notification' in window && Notification.permission === 'default') Notification.requestPermission()
}

function pitido () {
  if (!sonido || !audio) return
  const t = audio.currentTime
  for (const [inicio, frec] of [[0, 880], [0.22, 660], [0.44, 880]]) {
    const osc = audio.createOscillator()
    const vol = audio.createGain()
    osc.frequency.value = frec
    vol.gain.setValueAtTime(0.0001, t + inicio)
    vol.gain.exponentialRampToValueAtTime(0.25, t + inicio + 0.02)
    vol.gain.exponentialRampToValueAtTime(0.0001, t + inicio + 0.18)
    osc.connect(vol).connect(audio.destination)
    osc.start(t + inicio)
    osc.stop(t + inicio + 0.2)
  }
}

function avisar (lista) {
  pitido()
  if (lista.length === 1) {
    const s = lista[0]
    const lugar = s.ubicacion || 'sin ubicación'
    mostrarAviso(`<b>Nuevo SOS</b> ${escapar(tipo(s).nombre)} — ${escapar(lugar)}`, 'sos')
    if ('Notification' in window && Notification.permission === 'granted' && document.hidden) {
      new Notification(`SOS: ${tipo(s).nombre}`, { body: `${lugar} · ${s.personas} persona(s)` })
    }
  } else {
    mostrarAviso(`<b>${lista.length} SOS nuevos</b> llegaron mientras esta pantalla estaba desconectada`, 'sos')
  }
  for (const s of lista) resaltados.set(s.id, Date.now() + 10000)
  pintar()
}

function mostrarAviso (html, clase = '') {
  const el = document.createElement('div')
  el.className = `aviso ${clase}`
  el.innerHTML = html
  $('#avisos').prepend(el)
  setTimeout(() => el.classList.add('saliendo'), 6000)
  setTimeout(() => el.remove(), 6500)
}

// ---------------------------------------------------------------- pintar
const escapar = (t) => String(t ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]))
const tipo = (s) => TIPOS[s.emergencia] ?? { nombre: `Tipo ${s.emergencia}`, gravedad: 2 }
const hora = (ms) => new Date(ms).toLocaleTimeString('es-PE', { hour: '2-digit', minute: '2-digit' })
const horaSeg = (ms) => new Date(ms).toLocaleTimeString('es-PE', { hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23' })

function hace (ms) {
  const min = Math.round((Date.now() - ms) / 60000)
  if (min < 1) return 'hace un momento'
  if (min < 60) return `hace ${min} min`
  return `hace ${Math.floor(min / 60)} h ${min % 60} min`
}

function guardarYPintar () {
  pintar()
  try {
    localStorage.setItem(CLAVE_CACHE, JSON.stringify(historial))
  } catch (e) {
    console.error('No se pudo actualizar la copia local del historial', e)
    mostrarAviso('No se pudo guardar la copia local del navegador; revisa el almacenamiento.', 'error')
  }
}

const ORDEN_ESTADO = { pendiente: 0, en_camino: 1, atendido: 2 }
function ordenar (a, b) {
  const e = ORDEN_ESTADO[a.estado] - ORDEN_ESTADO[b.estado]
  if (e) return e
  return (tipo(b).gravedad - tipo(a).gravedad) || (b.recibido - a.recibido)
}

function pintar () {
  const casos = casosVisibles()
  const pendientes = casos.filter((s) => s.estado === 'pendiente')
  $('#num-pendientes').textContent = pendientes.length
  $('#num-camino').textContent = casos.filter((s) => s.estado === 'en_camino').length
  $('#num-personas').textContent = pendientes.reduce((n, s) => n + (s.personas || 0), 0)
  $('#num-total').textContent = casos.length
  document.title = pendientes.length ? `(${pendientes.length}) Chaski · Central` : 'Chaski · Central'

  const verRegistro = filtro === 'registro'
  $('#registro').hidden = !verRegistro
  $('#lista').hidden = verRegistro
  if (verRegistro) {
    $('#vacio').hidden = true
    return pintarRegistro()
  }

  const visibles = casos.filter((s) => filtro === 'todos' || s.estado === filtro).sort(ordenar)
  $('#lista').innerHTML = visibles.map(tarjeta).join('')
  $('#vacio').hidden = visibles.length > 0
  $('#vacio').textContent = casos.length
    ? 'No hay SOS en este filtro.'
    : estadoNodo.fuente === 'ninguna'
      ? 'Conecta el Nodo B: pulsa "Nodo B" arriba y elige su puerto COM.'
      : 'Esperando SOS… Cuando el Nodo B reciba uno por LoRa, aparecerá aquí al instante.'
}

function tarjeta (s) {
  const t = tipo(s)
  const grav = GRAVEDAD[t.gravedad] ?? GRAVEDAD[2]
  const coords = s.lat != null && s.lon != null ? `${s.lat.toFixed(5)}, ${s.lon.toFixed(5)}` : null
  const senal = s.rssi != null ? `RSSI ${s.rssi} dBm${s.snr != null ? ` · SNR ${s.snr} dB` : ''}` : null
  const recien = (resaltados.get(s.id) ?? 0) > Date.now() ? 'recien' : ''

  let accion
  if (s.guardadoPendiente) {
    accion = '<div class="guardado-pendiente">Recibido; guardado pendiente. Se reintentará.</div>'
  } else if (s.estado === 'pendiente') {
    accion = `<button class="confirmar" data-confirmar="${escapar(s.id)}">Vamos en camino</button>`
  } else if (s.estado === 'en_camino') {
    accion = `<div class="atendido"><b>En camino</b><span>${escapar(s.atendidoPor ?? '')} · ${s.atendidoEn ? hora(s.atendidoEn) : ''}</span>
      <button class="secundario" data-atendido="${escapar(s.id)}">Marcar atendido</button></div>`
  } else {
    accion = `<div class="atendido cerrado"><b>Atendido</b><span>${s.cerradoEn ? hora(s.cerradoEn) : ''}</span></div>`
  }
  if (s.radioComando) {
    accion += `<div class="meta">${s.radioConfirmado ? 'Teléfono confirmó recepción' : 'Respuesta pendiente de confirmación del teléfono'}</div>`
  }
  accion += `<button class="secundario" data-chat="${escapar(s.id)}">Chat (${(s.chat ?? []).length})</button>`

  return `
  <article class="tarjeta ${grav.clase} ${s.estado} ${recien}" data-id="${escapar(s.id)}">
    <div class="principal">
      <div class="titulo">
        <span class="codigo">${escapar(t.nombre)}</span>
        <span class="gravedad">${grav.texto}</span>
      </div>
      <div class="donde">
        <span class="zona">Zona: ${escapar(s.ubicacion || 'sin código')}</span>
        ${coords ? `<button class="coords" data-copiar="${coords}" title="Copiar coordenadas">GPS ${coords}</button>` : '<span class="sin-gps">sin GPS</span>'}
        <span class="personas">${s.personas} ${s.personas === 1 ? 'persona' : 'personas'}</span>
      </div>
      ${s.texto ? `<p class="texto">“${escapar(s.texto)}”</p>` : ''}
      <div class="meta">
        <span>Llegó ${hace(s.recibido)} (${hora(s.recibido)})</span>
        ${s.creado ? `<span>Enviado ${hora(s.creado)}</span>` : ''}
        ${senal ? `<span>${senal}</span>` : ''}
        ${s.saltosRestantes != null ? `<span>Saltos restantes ${s.saltosRestantes}</span>` : ''}
        <span class="id">ID ${escapar(s.id)}</span>
      </div>
    </div>
    <div class="accion">${accion}</div>
  </article>`
}

// ---------------------------------------------------------------- exportar CSV
function exportarCsv () {
  if (!historial.length) return mostrarAviso('No hay SOS para exportar')
  const cols = ['id', 'tipo', 'gravedad', 'personas', 'ubicacion', 'lat', 'lon', 'texto', 'estado', 'atendidoPor',
    'creado', 'recibido', 'atendidoEn', 'cerradoEn', 'saltosRestantes', 'rssi', 'snr', 'bateria']
  const celda = (v) => `"${String(v ?? '').replace(/"/g, '""')}"`
  const fecha = (ms) => (ms ? new Date(ms).toLocaleString('es-PE') : '')
  const filas = historial.map((s) => cols.map((c) => celda(
    c === 'tipo' ? tipo(s).nombre
      : c === 'gravedad' ? (GRAVEDAD[tipo(s).gravedad]?.texto ?? '')
        : ['creado', 'recibido', 'atendidoEn', 'cerradoEn'].includes(c) ? fecha(s[c])
          : s[c]
  )).join(';'))
  const csv = '﻿' + [cols.join(';'), ...filas].join('\r\n') // BOM + ";" para que Excel lo abra bien
  const a = document.createElement('a')
  a.href = URL.createObjectURL(new Blob([csv], { type: 'text/csv' }))
  a.download = `chaski-sos-${new Date().toISOString().slice(0, 16).replace(/[:T]/g, '-')}.csv`
  a.click()
  URL.revokeObjectURL(a.href)
}

// ---------------------------------------------------------------- eventos
$('#lista').addEventListener('click', (e) => {
  const boton = e.target.closest('button')
  if (!boton) return
  if (boton.dataset.confirmar) confirmar(boton.dataset.confirmar)
  if (boton.dataset.atendido) marcarAtendido(boton.dataset.atendido)
  if (boton.dataset.chat) abrirChat(boton.dataset.chat)
  if (boton.dataset.copiar) {
    navigator.clipboard?.writeText(boton.dataset.copiar)
    mostrarAviso('Coordenadas copiadas')
  }
})

function pintarChat () {
  const sos = casosVisibles().find((s) => s.id === chatCaso)
  $('#chat-caso').textContent = chatCaso ?? ''
  $('#chat-mensajes').innerHTML = (sos?.chat ?? []).map((m) => `
    <p><b>${m.autor === 'hospital' ? 'Hospital' : 'Teléfono'}</b>: ${escapar(m.texto)}
    <small>${m.guardadoPendiente ? 'Recibido; guardado pendiente' : m.autor === 'hospital' ? (m.confirmado ? 'Recibido por rescatista' : 'Pendiente de recepción') : 'Recibido en la central'}</small></p>`).join('') || '<p>Sin mensajes todavía.</p>'
  $('#chat-enviar').disabled = !!sos?.guardadoPendiente
  if (sos?.guardadoPendiente) $('#chat-estado').textContent = 'Espera a que se guarde el SOS para responder.'
  else if (!chatPendiente && $('#chat-estado').textContent === 'Espera a que se guarde el SOS para responder.') {
    $('#chat-estado').textContent = 'Máximo 160 bytes UTF-8.'
  }
}

function abrirChat (id) {
  chatCaso = id
  pintarChat()
  $('#dialogo-chat').showModal()
}

$('#chat-cerrar').addEventListener('click', () => $('#dialogo-chat').close())
$('#form-chat').addEventListener('submit', (e) => {
  e.preventDefault()
  const texto = $('#chat-texto').value.trim()
  const length = new TextEncoder().encode(texto).length
  if (!cliente?.connected) {
    $('#chat-estado').textContent = 'Sin conexión con la central; mensaje no enviado.'
    return
  }
  if (length < 1 || length > 160) {
    $('#chat-estado').textContent = 'El mensaje debe tener entre 1 y 160 bytes UTF-8.'
    return
  }
  if (chatPendiente && (chatPendiente.id !== chatCaso || chatPendiente.texto !== texto)) {
    $('#chat-estado').textContent = 'Espera a que se guarde el mensaje anterior o reinténtalo.'
    return
  }
  if (!chatPendiente) {
    const raw = Array.from(crypto.getRandomValues(new Uint8Array(16)), (n) => n.toString(16).padStart(2, '0')).join('')
    chatPendiente = { id: chatCaso, texto, solicitud: `${raw.slice(0, 8)}-${raw.slice(8, 12)}-${raw.slice(12, 16)}-${raw.slice(16, 20)}-${raw.slice(20)}` }
  }
  const solicitud = chatPendiente.solicitud
  cliente.publish('mallasos/chat', JSON.stringify(chatPendiente), { qos: 1 }, (error) => {
    if (chatPendiente?.solicitud !== solicitud) return
    $('#chat-estado').textContent = error
      ? 'No se pudo enviar; reintenta sin cambiar el mensaje.'
      : 'Enviado a la central; esperando guardado. Puedes reintentar.'
  })
})

document.querySelectorAll('.filtros button').forEach((b) => b.addEventListener('click', () => {
  filtro = b.dataset.filtro
  document.querySelectorAll('.filtros button').forEach((x) => x.classList.toggle('activo', x === b))
  pintar()
}))

$('#boton-sonido').addEventListener('click', () => {
  sonido = !sonido
  localStorage.setItem(CLAVE_SONIDO, sonido ? 'si' : 'no')
  $('#boton-sonido').textContent = `Sonido: ${sonido ? 'sí' : 'no'}`
  prepararAvisos()
})
$('#boton-sonido').textContent = `Sonido: ${sonido ? 'sí' : 'no'}`
$('#boton-exportar').addEventListener('click', exportarCsv)
$('#boton-nombre').addEventListener('click', pedirNombre)
$('#estado-nodo').addEventListener('click', abrirDialogoNodo)

// Tema claro / oscuro (solo visual; la preferencia queda en este navegador)
function pintarBotonTema () {
  const oscuro = document.documentElement.dataset.tema === 'oscuro'
  $('#boton-tema').textContent = oscuro ? 'Tema claro' : 'Tema oscuro'
}
$('#boton-tema').addEventListener('click', () => {
  const tema = document.documentElement.dataset.tema === 'oscuro' ? 'claro' : 'oscuro'
  document.documentElement.dataset.tema = tema
  localStorage.setItem('chaski.tema', tema)
  pintarBotonTema()
})
pintarBotonTema()
document.addEventListener('click', () => prepararAvisos(), { once: true })

setInterval(() => { if (filtro !== 'registro') pintar() }, 30000) // refresca los "hace X min"

// ---------------------------------------------------------------- inicio
pintar()
if (nombrePantalla()) {
  $('#boton-nombre').textContent = nombrePantalla()
  conectar()
} else {
  pedirNombre()
}
