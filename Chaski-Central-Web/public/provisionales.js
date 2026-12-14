export function combinarProvisionales (historial, provisionales) {
  const casos = new Map(historial.map((s) => [s.id, { ...s, chat: [...(s.chat ?? [])] }]))
  for (const item of provisionales) {
    if (item.tipo === 'sos' && !casos.has(item.sos.id)) {
      casos.set(item.sos.id, { ...item.sos, chat: [], guardadoPendiente: true })
    }
  }
  for (const item of provisionales) {
    if (item.tipo !== 'chat') continue
    const sos = casos.get(item.caso)
    if (sos && !sos.chat.some((chat) => chat.id === item.chat.id)) {
      sos.chat.push({ ...item.chat, guardadoPendiente: true })
    }
  }
  return [...casos.values()]
}
