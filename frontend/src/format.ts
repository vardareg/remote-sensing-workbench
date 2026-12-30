const dateFmt = new Intl.DateTimeFormat(undefined, {
  day: 'numeric',
  month: 'short',
  year: 'numeric',
})

const timeFmt = new Intl.DateTimeFormat(undefined, {
  hour: '2-digit',
  minute: '2-digit',
})

const dateTimeFmt = new Intl.DateTimeFormat(undefined, {
  day: 'numeric',
  month: 'short',
  hour: '2-digit',
  minute: '2-digit',
})

const dateTimeFullFmt = new Intl.DateTimeFormat(undefined, {
  day: 'numeric',
  month: 'short',
  year: 'numeric',
  hour: '2-digit',
  minute: '2-digit',
  second: '2-digit',
})

const integerFmt = new Intl.NumberFormat(undefined, { maximumFractionDigits: 0 })
const oneDecimalFmt = new Intl.NumberFormat(undefined, { minimumFractionDigits: 1, maximumFractionDigits: 1 })
const twoDecimalFmt = new Intl.NumberFormat(undefined, { minimumFractionDigits: 2, maximumFractionDigits: 2 })
const degreeFmtCache = new Map<number, Intl.NumberFormat>()

function degreeFmt(digits: number) {
  let fmt = degreeFmtCache.get(digits)
  if (!fmt) {
    fmt = new Intl.NumberFormat('en-US', { minimumFractionDigits: digits, maximumFractionDigits: digits })
    degreeFmtCache.set(digits, fmt)
  }
  return fmt
}

export function formatDate(value: string) {
  const date = new Date(value)
  return Number.isFinite(date.getTime()) ? dateFmt.format(date) : value
}

export function formatTime(value: string) {
  const date = new Date(value)
  return Number.isFinite(date.getTime()) ? timeFmt.format(date) : value
}

export function formatDateTime(value: string) {
  const date = new Date(value)
  return Number.isFinite(date.getTime()) ? dateTimeFmt.format(date) : value
}

export function formatDateTimeFull(value: string) {
  const date = new Date(value)
  return Number.isFinite(date.getTime()) ? dateTimeFullFmt.format(date) : value
}

export function formatPackageSize(bytes: number) {
  if (bytes < 1024) return formatBytes(bytes)
  if (bytes < 1024 * 1024) return oneDecimalFmt.format(bytes / 1024) + '\u00a0KiB'
  return twoDecimalFmt.format(bytes / (1024 * 1024)) + '\u00a0MiB'
}

export function formatBytes(bytes: number) {
  if (!Number.isFinite(bytes) || bytes < 0) return '—'
  if (bytes < 1024) return `${integerFmt.format(bytes)}\u00a0B`
  if (bytes < 1024 * 1024) return `${oneDecimalFmt.format(bytes / 1024)}\u00a0KB`
  return `${twoDecimalFmt.format(bytes / (1024 * 1024))}\u00a0MB`
}

export function formatNumber(value: number | null, digits = 4) {
  if (value === null || !Number.isFinite(value)) return 'NoData'
  if (Math.abs(value) >= 1000 || Number.isInteger(value)) {
    return new Intl.NumberFormat('en-US', { useGrouping: false, maximumFractionDigits: 0 }).format(value)
  }
  return new Intl.NumberFormat('en-US', { useGrouping: false, maximumFractionDigits: digits }).format(value)
}

export function formatDegree(value: number, positive: string, negative: string, digits = 3) {
  return `${degreeFmt(digits).format(Math.abs(value))}°${value < 0 ? negative : positive}`
}

export function formatCoordInput(value: number, digits = 6) {
  return Number(value.toFixed(digits)).toString()
}

export function formatParameterLabel(name: string) {
  const spaced = name
    .replaceAll(/([a-z0-9])([A-Z])/g, '$1 $2')
    .replaceAll(/[_-]+/g, ' ')
    .trim()
  return spaced ? spaced[0].toUpperCase() + spaced.slice(1) : name
}
