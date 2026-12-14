// Aedes descarta paquetes del mismo broker que llegan fuera de orden.
// Serializar también las publicaciones de clientes evita que adelanten a las locales.
export function ordenarPublicaciones (broker) {
  const publicar = broker.publish.bind(broker)
  const pendientes = []
  let publicando = false

  function siguiente () {
    if (publicando || pendientes.length === 0) return
    publicando = true
    const { packet, client, callback } = pendientes.shift()
    publicar(packet, client, (error) => {
      try {
        if (callback) callback(error)
        else if (error) console.error(`[MQTT] No se pudo publicar ${packet.topic}: ${error.message}`)
      } finally {
        publicando = false
        siguiente()
      }
    })
  }

  broker.publish = (packet, client, callback) => {
    if (typeof client === 'function') {
      callback = client
      client = null
    }
    pendientes.push({ packet, client, callback })
    siguiente()
  }
}
