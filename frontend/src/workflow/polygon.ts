import type { ProductGrid } from '../api/products'

export type Vertex = { x: number, y: number }
export const vertexLimit = 128

export function vertices(encoded: string) {
  if (encoded.length > vertexLimit * 20) return []
  const pairs = encoded.split(',')
  if (pairs.some(pair => !/^-?\d{1,8} -?\d{1,8}$/.test(pair))) return []
  return pairs.map(pair => {
    const [x, y] = pair.split(' ').map(Number)
    return { x, y }
  })
}

export function envelope(points: Vertex[]) {
  const x = points.map(p => p.x)
  const y = points.map(p => p.y)
  return { west: Math.min(...x), east: Math.max(...x), south: Math.min(...y), north: Math.max(...y) }
}

function turn(a: Vertex, b: Vertex, c: Vertex) {
  return (b.x - a.x) * (c.y - a.y) - (b.y - a.y) * (c.x - a.x)
}

function overlaps(a: number, b: number, c: number, d: number) {
  return Math.max(Math.min(a,b), Math.min(c,d)) <= Math.min(Math.max(a,b), Math.max(c,d))
}

export function polygonError(points: Vertex[]) {
  const n = points.length
  if (!n) return 'Enter easting and northing in whole metres on each line.'
  if (n < 3 || n > vertexLimit) return 'Use 3 to 128 vertices.'
  if (new Set(points.map(({x,y}) => x + ' ' + y)).size !== n) {
    return 'Use distinct vertices. The last edge closes automatically.'
  }
  for (let i = 0; i < n; i++) {
    const a = points[i], b = points[(i+1)%n], next = points[(i+2)%n]
    if (turn(a,b,next) === 0 && (a.x-b.x)*(next.x-b.x) + (a.y-b.y)*(next.y-b.y) > 0) {
      return 'Polygon has zero area or an edge doubles back.'
    }
    for (let j = i + 2; j < n; j++) {
      if (i === 0 && j === n-1) continue
      const c = points[j], d = points[(j+1)%n]
      if (overlaps(a.x,b.x,c.x,d.x) && overlaps(a.y,b.y,c.y,d.y)
          && Math.sign(turn(a,b,c)) * Math.sign(turn(a,b,d)) <= 0
          && Math.sign(turn(c,d,a)) * Math.sign(turn(c,d,b)) <= 0) {
        return 'Edges ' + (i+1) + ' and ' + (j+1) + ' intersect. Move a vertex to avoid crossing or touching.'
      }
    }
  }
}

// Count closed spans of centres, including horizontal edges and isolated maxima.
// Merge overlaps at vertices before counting, without allocating a scene-sized mask.
export function countCentres(grid: ProductGrid, points: Vertex[], row: number, height: number,
  fromColumn = 0, toColumn = grid.width) {
  const step = grid.metres
  const first = grid.transform[0] + step / 2
  let count = 0
  for (let r = row; r < row + height; r++) {
    const y = grid.transform[3] - (r + .5) * step
    const crossings: number[] = []
    const spans: [number, number][] = []
    for (let i = 0; i < points.length; i++) {
      const a = points[i], b = points[(i+1) % points.length]
      if (a.y === y) {
        const end = b.y === y ? b.x : a.x
        spans.push([Math.min(a.x,end), Math.max(a.x,end)])
      }
      if ((a.y > y) !== (b.y > y)) {
        crossings.push((a.x * (b.y-a.y) + (b.x-a.x) * (y-a.y)) / (b.y-a.y))
      }
    }
    crossings.sort((a,b) => a-b)
    for (let i = 0; i < crossings.length; i += 2) spans.push([crossings[i], crossings[i+1]])
    spans.sort((a,b) => a[0]-b[0])
    let next = fromColumn
    for (const [left,right] of spans) {
      const start = Math.max(next, Math.ceil((left-first)/step))
      const end = Math.min(toColumn, Math.floor((right-first)/step) + 1)
      count += Math.max(0, end-start)
      next = Math.max(next,end)
    }
  }
  return count
}
