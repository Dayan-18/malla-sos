// Tipos de emergencia: los mismos 5 de la app MALLA-SOS (codec/PayloadCodec.kt, EmergencyType).
// gravedad: 3 = crítica, 2 = alta, 1 = media  (sirve para ordenar la lista; es provisional)

export const TIPOS = {
  1: { nombre: 'Herido', gravedad: 2 },
  2: { nombre: 'Atrapado', gravedad: 3 },
  3: { nombre: 'Médico', gravedad: 3 },
  4: { nombre: 'Incendio', gravedad: 3 },
  5: { nombre: 'Otro', gravedad: 1 }
}

export const GRAVEDAD = {
  3: { texto: 'Crítica', clase: 'critica' },
  2: { texto: 'Alta', clase: 'alta' },
  1: { texto: 'Media', clase: 'media' }
}
