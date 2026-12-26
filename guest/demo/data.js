// Public sample build. Does not accept or transmit session keys.
export const sample = true
const requested = new URLSearchParams(location.search).get('n')
const count = requested && /^\d+$/.test(requested) ? Math.min(7, Number(requested)) : 4

export async function getSet() {
  if (requested === 'expired') throw new Error('410')
  return { filenames: Array.from({ length: count }, (_, i) => 'booth-sample-' + (i + 1) + '.jpg') }
}

export async function getPhoto(index) {
  const response = await fetch("./samples/" + (index + 1) + ".jpg")
  if (!response.ok) throw new Error("503")
  return response.blob()
}
