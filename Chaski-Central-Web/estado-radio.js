const ID = /^[0-9A-F]{12}$/

export function cambiarEstado (sos, estado, por, ahora) {
  if (!sos || !ID.test(sos.id)) return false
  if (estado === 'en_camino' && sos.estado === 'pendiente') {
    sos.estado = estado
    sos.atendidoPor = por
    sos.atendidoEn = ahora
    sos.radioComando = 'ACK'
  } else if (estado === 'atendido' && sos.estado === 'en_camino') {
    sos.estado = estado
    sos.cerradoEn = ahora
    sos.radioComando = 'DONE'
  } else return false
  sos.radioConfirmado = false
  return true
}

export function registrarRecepcion (historial, linea) {
  const match = /^RCV,(ACK|DONE),([0-9A-F]{12})$/.exec(linea)
  if (!match) return false
  const sos = historial.find((item) => item.id === match[2])
  if (!sos || sos.radioComando !== match[1] || sos.radioConfirmado) return false
  sos.radioConfirmado = true
  return true
}

export function aplicarEstadoRemoto (sos, command, ahora) {
  if (!sos || !ID.test(sos.id) || !['ACK', 'DONE'].includes(command)) return false
  let updated = false
  if (sos.estado === 'pendiente') {
    updated = cambiarEstado(sos, 'en_camino', 'Rescatista (LoRa)', ahora)
  }
  if (command === 'DONE' && sos.estado === 'en_camino') {
    updated = cambiarEstado(sos, 'atendido', 'Rescatista (LoRa)', ahora) || updated
  }
  if (!updated && sos.radioConfirmado === true && sos.radioComando) {
    sos.radioConfirmado = false
    updated = true
  }
  return updated
}

export function respuestasPendientes (historial) {
  return historial.filter((s) => ID.test(s.id) &&
    (s.radioComando === 'ACK' || s.radioComando === 'DONE') && s.radioConfirmado === false)
}
