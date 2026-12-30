import { newProjectLink } from '../workspace/navigation'
import { productStatus, productName, credit, sceneCode } from '../api/products'
import { indices, indexReasons, type Detail } from '../api/library'
import { formatPackageSize, formatDegree } from '../format'
import { Thumbnail } from './Library'

const explanations: Record<string, string> = {
  UNSUPPORTED_LEVEL: 'Choose a Sentinel-2 Level-2A product with one SAFE tile.',
  UNSUPPORTED_BASELINE: 'Choose a product with processing baseline 04.00 or later and band offsets.',
  INVALID_TAR: 'The TAR is incomplete or has an unsupported layout. Choose the original download.',
  TAR_LIMIT: 'The number of files or their size exceeds the configured limits.',
  INVALID_CHECKSUM: 'The files do not match the checksums in the delivery. Download the original package again.',
  MISSING_LANDSAT_BAND: 'Choose a Landsat product with SR_B4, SR_B5, QA_PIXEL and QA_RADSAT.',
  INVALID_ZIP: 'The ZIP is incomplete or has an unsupported layout. Choose the original download.',
  ZIP_LIMIT: 'The number of files or their expanded size exceeds the configured limits.',
  UNSAFE_MEMBER: 'The archive contains an unsafe or unsupported file. Choose the original, unmodified archive.',
  EXTERNAL_REFERENCE: 'The metadata refers to an external file. Choose a self-contained package.',
  MIXED_PRODUCT: 'The product, tile and band identifiers must all belong to one acquisition.',
  INVALID_METADATA: 'Required product or tile metadata is missing or inconsistent.',
  INVALID_MANIFEST: 'The package inventory is incomplete or uses an unsupported checksum.',
  MISSING_MEMBER: 'The archive is missing a file listed in its inventory.',
  MISSING_BAND: 'A band is missing. Check the original package for B04 and B08 at 10 m and SCL at 20 m.',
  MEMBER_MISMATCH: 'A file failed its size or checksum check. Download the original package again.',
  INVALID_GRID: 'The native grids do not match the tile coordinates or resolution.',
  INVALID_QUALITY: 'The scene classification codes are incomplete or inconsistent.',
  INVALID_CALIBRATION: 'The product is missing valid band offsets, scaling or NoData information.',
  INVALID_BAND: 'A band has an unexpected format or sample type.',
  GDAL_UNAVAILABLE: 'Local GDAL tools are unavailable. Check the installation and restart the server before retrying.',
  INSPECTION_INTERRUPTED: 'The server stopped during inspection. Retry with the saved archive.',
  INSPECTION_FAILED: 'The file could not be verified. Check the stored archive, disk space and local GDAL tools.',
}

export function ProductStage({ detail }: { detail: Detail }) {
  const { item, product } = detail
  if (!product) return <div className="library-stage-card">
    <h2>{productStatus(item)}</h2>
    <p className="mono product-name">{item.displayName}</p>
    {item.inspectionState === 'PENDING' ? <>
      <progress aria-label="Inspecting satellite package" />
      <p>Checking files, band grids and metadata. You can reopen this record while inspection continues.</p>
    </> : <p>{explanations[item.errorCode ?? ''] ?? 'Choose an original Sentinel-2 ZIP or Landsat TAR.'}</p>}
  </div>
  return <>
    <div className="library-stage-top">
      <span className="preview-label">Preview</span>
      <span>{product.previewBand === 'TCI' ? 'True colour' : 'Red band · ' + product.previewBand}</span>
      <span className="stage-badge">{sceneCode(product)}</span>
    </div>
    <div className="product-preview">
      <Thumbnail item={item} eager width={512} height={512} alt={`${productName(product.productId)} preview from ${product.acquiredAt.slice(0, 10)}`} />
    </div>
    <div className="product-credit">
      <span className="mono">{product.productId}</span>
      <span>{credit(product)}</span>
    </div>
  </>
}

function utc(value: string) {
  return new Date(value).toISOString().slice(0, 19).replace('T', ' ')
}

export function ProductInspector({ detail, retry, review, busy }: {
  detail: Detail
  retry: () => void
  review: (id: string) => void
  busy: boolean
}) {
  const { item, product, coverage, duplicateItemId } = detail
  return <>
    <div>
      <h2>{product ? productName(product.productId) : 'Satellite package'}</h2>
      <p role="status" className={product ? 'product-ready' : undefined}>{productStatus(item)}</p>
      {product && <a className="action" href={newProjectLink(item.itemId)}>Start analysis project</a>}
    </div>
    {item.inspectionState === 'ERROR' && <button type="button" className="primary" disabled={busy} onClick={retry}>Retry inspection</button>}
    {duplicateItemId && <button className="outline" type="button" disabled={busy}
      onClick={() => review(duplicateItemId)}>Review identical earlier package</button>}
    <div className="inspector-section">
      <dl className="meta-grid">
        {item.acquiredAt && <><dt>Acquired (UTC)</dt><dd className="mono">{utc(item.acquiredAt)}</dd></>}
        <dt>Uploaded (UTC)</dt><dd className="mono">{utc(item.createdAt)}</dd>
        <dt>Archive size</dt><dd className="mono">{formatPackageSize(item.sizeBytes)}</dd>
        {product && <>
          <dt>Analyses</dt><dd>{indices(detail).join(' · ')}</dd>
          <dt>Baseline</dt><dd className="mono">{product.baseline}</dd>
          <dt>Source CRS</dt><dd className="mono">EPSG:{product.grids[0].epsg}</dd>
        </>}
      </dl>
    </div>
    {product && coverage && <>
      <div className="inspector-section">
        <h3>Native grids</h3>
        {product.grids.map(grid => <div key={grid.metres} className="product-grid">
          <strong>{grid.metres} m</strong>
          <span className="mono">{grid.width} × {grid.height} px</span>
          <small className="mono">{grid.bands.map(band => band.code).join('  ') || 'No native bands'}</small>
        </div>)}
        <small>{product.version === 2 ? 'QA_PIXEL and QA_RADSAT contain quality flags. A zero SR sample means no data.'
          : 'SCL records scene classes at 20 m. NoData is 0.'}</small>
        {Object.entries(indexReasons(detail)).map(([op, reason]) => <small key={op}>{op} unavailable. {reason}.</small>)}
      </div>
      <div className="inspector-section">
        <h3>WGS 84 coverage</h3>
        <dl className="meta-grid">
          <dt>Latitude</dt><dd className="mono">{formatDegree(coverage.south, 'N', 'S')} to {formatDegree(coverage.north, 'N', 'S')}</dd>
          <dt>Longitude</dt><dd className="mono">{formatDegree(coverage.west, 'E', 'W')} to {formatDegree(coverage.east, 'E', 'W')}</dd>
        </dl>
      </div>
    </>}
    <details className="product-source">
      <summary>Archive details</summary>
      <p className="mono">{item.displayName}</p>
      <strong>SHA-256</strong>
      <p className="mono">{detail.archiveSha256}</p>
      {product && <p>Inspected with GDAL {product.gdalVersion}</p>}
    </details>
  </>
}
