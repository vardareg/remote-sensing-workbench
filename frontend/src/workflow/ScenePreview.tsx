import type { Item } from '../api/library'
import type { ProductGrid } from '../api/products'
import { Thumbnail } from '../library/Library'

export type Frame = { west: number, north: number, width: number, height: number }

export function tileFrame(grid: ProductGrid): Frame {
  return {
    west: grid.transform[0], north: grid.transform[3],
    width: grid.width * grid.metres, height: grid.height * grid.metres,
  }
}

// Both dates use the earlier acquisition's viewport, including shifted Landsat origins.
export function ScenePreview({ item, tile, view, alt }: { item: Item, tile: Frame, view: Frame, alt: string }) {
  return <div className="polygon-tile" style={{
    width: tile.width / view.width * 100 + '%', height: tile.height / view.height * 100 + '%',
    left: (tile.west - view.west) / view.width * 100 + '%',
    top: (view.north - tile.north) / view.height * 100 + '%',
  }}><Thumbnail key={item.itemId} item={item} eager alt={alt} /></div>
}
