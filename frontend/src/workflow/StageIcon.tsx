import type { Template } from './graph'

const paths: Record<string, string> = {
  'generic-geotiff-ingestor': 'M3 4H21V20H3ZM3 17l5-5 4 4 4-6 5 6M9 8a1 1 0 1 1-2 0 1 1 0 1 1 2 0',
  'raster.prepare': 'M3 7h5m4 0h9M3 17h10m4 0h4M8 5h4v4H8zM13 15h4v4h-4z',
  'band-math': 'M3 6h6M6 3v6M15 6h6M3 15l6 6M3 21l6-6M15 16h6m-6 4h6',
  'spectral-profile': 'M2 13h4l3-9 5 16 3-9h5',
  'result-join': 'M3 7l9-5 9 5v10l-9 5-9-5zM3 7l9 5 9-5m-9 5v10',
}

export function StageIcon({ template }: { template: Template }) {
  return (
    <svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor"
      strokeWidth="1.7" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <path d={Object.hasOwn(paths, template.id) ? paths[template.id] : 'M5 5h14v14H5zM2 9h3M2 15h3M19 9h3M19 15h3M9 2v3M15 2v3M9 19v3M15 19v3'} />
    </svg>
  )
}
