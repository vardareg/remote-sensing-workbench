import { useEffect, useRef, useState } from 'react'
import { pairIssue, uploadProduct, retryProduct, indices, indexReasons, getImage, registerImage, type Detail } from '../api/library'
import { usePackageInspection } from './usePackageInspection'
import { productReader, productStatus } from '../api/products'
import { libraryLink } from '../workspace/navigation'
import { uploadFile, type Upload } from '../api/platform'
import { BandDisplayControls } from './BandDisplayControls'
import {
  bandDisplayKeys,
  displayCaption,
  previewSpec,
  readBandDisplay,
  saveBandDisplay,
  type BandDisplayState,
} from './bandDisplay'
import { ImageLabel, Library, Thumbnail, UploadRequirements } from './Library'

type Props = {
  accept?: string
  reader?: string
  onConfirm: (upload: Upload | { artifactId: string, type: 'UPLOADED_PRODUCT' }, detail: Detail, display?: BandDisplayState) => void
  firstDate?: Detail
  projectSetup?: boolean
}

export default function ImagePicker({ onConfirm, projectSetup = false, firstDate, accept, reader }: Props) {
  const [browse, setBrowse] = useState(projectSetup || accept === 'UPLOADED_PRODUCT')
  const [file, setFile] = useState<File>()
  const [detail, setDetail] = useState<Detail>()
  const [display, setDisplay] = useState<BandDisplayState>()
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  const request = useRef<AbortController | null>(null)
  const uploaded = useRef<string | null>(null)
  useEffect(() => () => request.current?.abort(), [])

  const transferKey = useRef<string | undefined>(undefined)
  const packageFile = projectSetup && !!file && /\.(zip|tar)$/i.test(file.name)
  usePackageInspection(detail?.item.inspectionState === 'PENDING' ? detail.item.itemId : undefined, setDetail, setError)

  const landsat = firstDate?.product?.version === 2
  const extension = firstDate ? (landsat ? '.tar' : '.zip') : undefined
  const familyFormat = landsat ? 'Landsat 8/9 Collection 2 Level-2 TAR' : 'Sentinel-2 L2A ZIP'
  const incompatibility = firstDate && detail?.product ? pairIssue(firstDate, detail) : undefined

  function updateDisplay(next: BandDisplayState) {
    setDisplay(next)
    if (detail) {
      saveBandDisplay(bandDisplayKeys({ itemId: detail.item.itemId, uploadId: detail.item.uploadId }), next)
    }
  }

  function reset() {
    request.current?.abort()
    transferKey.current = undefined
    uploaded.current = null
    setBusy(false)
    setFile(undefined)
    setDetail(undefined)
    setDisplay(undefined)
    setError('')
  }

  async function inspect(load: (signal: AbortSignal) => Promise<Detail>) {
    request.current?.abort()
    const controller = new AbortController()
    request.current = controller
    const { signal } = controller
    setBusy(true)
    setDetail(undefined)
    setDisplay(undefined)
    setError('')
    try {
      const image = await load(signal)
      if (!signal.aborted) {
        setDetail(image)
        if (image.raster) {
          setDisplay(readBandDisplay(
            bandDisplayKeys({ itemId: image.item.itemId, uploadId: image.item.uploadId }),
            image.raster.bandNames,
          ))
        }
      }
    } catch (failure) {
      if (!signal.aborted) setError(failure instanceof Error ? failure.message : 'Could not inspect image.')
    } finally {
      if (!signal.aborted) setBusy(false)
    }
  }

  function submit(nextFile: File) {
    if (packageFile) {
      if (!nextFile.size) {
        setError('Choose a non-empty satellite package.')
        return
      }
      const key = transferKey.current ?? crypto.randomUUID()
      transferKey.current = key
      void inspect(signal => uploadProduct(nextFile, key, signal))
      return
    }
    if (accept === 'UPLOADED_PRODUCT') {
      setError('Choose a Sentinel-2 ZIP or Landsat TAR.')
      return
    }
    if (!nextFile.size || nextFile.size > 1048576) {
      setError('Choose a non-empty GeoTIFF up to 1 MB.')
      return
    }
    void inspect(async signal => {
      if (!uploaded.current) {
        const upload = await uploadFile(nextFile, signal)
        signal.throwIfAborted()
        uploaded.current = upload.artifactId
      }
      return registerImage(uploaded.current, signal)
    })
  }

  const type = detail?.item.kind ?? 'UPLOADED_GEOTIFF'
  const wrongReader = accept === 'UPLOADED_PRODUCT' && detail?.product && reader && productReader(detail.product) !== reader
  const upload = !incompatibility && !wrongReader && detail?.item.inspectionState === 'READY' && (detail.raster || detail.product)
    && (!accept || type === accept) ? { artifactId: detail.item.uploadId, type } : undefined
  const duplicate = detail?.duplicateItemId
  const spec = detail?.raster && display ? previewSpec(display, detail.raster.bandNames) : undefined
  return (
    <>
      <section>
        {projectSetup && <div className="image-source-switch" role="group" aria-label="Image source">
          {[true, false].map(library => <button key={String(library)} type="button" aria-pressed={browse === library}
            disabled={busy}
            onClick={() => { if (browse !== library) { reset(); setBrowse(library) } }}>
            {library ? 'Data Library' : 'My computer'}
          </button>)}
        </div>}
        {!projectSetup && accept !== 'UPLOADED_PRODUCT' && <button type="button" className="outline" onClick={() => { reset(); setBrowse(!browse) }}>
          {browse ? 'Upload a new file' : 'Choose from Data Library'}
        </button>}
        {browse && !detail && !busy && (
          <Library picker firstDate={firstDate} choose={item => inspect(signal => item.kind !== 'UPLOADED_PRODUCT' && item.inspectionState === 'ERROR'
            ? registerImage(item.uploadId, signal) : getImage(item.itemId, signal))} />
        )}
        {!browse && (
          <>
            <label className={detail ? 'picker compact' : 'picker'}>
              <strong>{detail ? 'Choose another file' : file?.name ?? (projectSetup ? 'Choose a local file' : 'Choose a GeoTIFF file')}</strong>
              {projectSetup && <small>{firstDate ? familyFormat : 'Sentinel-2 L2A ZIP or Landsat 8/9 Collection 2 Level-2 TAR'}</small>}
              {accept !== 'UPLOADED_PRODUCT' && <UploadRequirements />}
              <input type="file" name={projectSetup ? 'imagery' : 'geotiff'} aria-label={projectSetup ? 'Local imagery file' : 'GeoTIFF file'}
                accept={extension ?? (projectSetup ? (accept === 'UPLOADED_PRODUCT' ? '.zip,.tar' : '.zip,.tar,.tif,.tiff') : '.tif,.tiff,image/tiff')} disabled={busy}
                onChange={e => {
                  const selected = e.target.files?.[0]
                  reset()
                  if (selected && extension && !selected.name.toLowerCase().endsWith(extension)) {
                    e.target.value = ''
                    setError('Choose a ' + familyFormat + ' for the second date.')
                  } else setFile(selected)
                }} />
            </label>
            {!detail && (
              <button type="button" className="upload primary" disabled={!file || busy} onClick={() => file && submit(file)}>
                {uploaded.current ? 'Retry inspection' : 'Upload file'}
              </button>
            )}
          </>
        )}
        {busy && <p role="status">{packageFile ? 'Transferring satellite package…' : 'Checking image…'}</p>}
        {error && <p role="alert">{error}</p>}
        {detail && (
          <div className={detail.product ? 'image-info package-preview' : 'image-info'}>
            {browse && <button type="button" className="outline" onClick={reset}>Back to images</button>}
            <ImageLabel item={detail.item} />
            {incompatibility && <p role="alert">{incompatibility}</p>}
            {wrongReader && !incompatibility && <p role="alert">This reader requires {reader === 'landsat-c2-l2'
              ? 'a Landsat 8 or 9 Collection 2 Level-2 product' : 'a Sentinel-2 L2A product'}.</p>}
            {accept && type !== accept && <p role="alert">This input requires {accept === 'UPLOADED_PRODUCT'
              ? 'an inspected satellite package' : 'a supported GeoTIFF'}.</p>}
            {browse && <small>Used in {detail.projectCount} current {detail.projectCount === 1 ? 'draft' : 'drafts'}.
              Initial project selections and past runs can also prevent deletion.</small>}
            {detail.raster && (
              <>
                <div className="picker-preview-head">
                  <span className="preview-label light">Preview</span>
                  <small className="mono">{display ? displayCaption(display, detail.raster.bandNames) : 'First band preview'}</small>
                </div>
                <Thumbnail key={detail.item.itemId}
                  item={detail.item} spec={spec} eager
                  width={detail.raster.width} height={detail.raster.height} />
                {display && (
                  <BandDisplayControls bands={detail.raster.bandNames} value={display} onChange={updateDisplay} />
                )}
                <small className="mono">
                  {detail.raster.width} × {detail.raster.height} px, EPSG:{detail.raster.srid}, bands: {detail.raster.bandNames.join(', ')}
                </small>
                <p>{indices(detail).length ? `Compatible indices: ${indices(detail).join(', ')}` : 'No compatible indices'}</p>
                {Object.entries(indexReasons(detail)).map(([op, reason]) => <p key={op}>{op}: {reason}</p>)}
                {duplicate && (
                  <button type="button" className="outline" onClick={() => { setBrowse(true); void inspect(signal => getImage(duplicate, signal)) }}>
                    Review identical earlier image
                  </button>
                )}
              </>
            )}
            {detail.item.kind === 'UPLOADED_PRODUCT' && <>
              <p role="status">{productStatus(detail.item)}{detail.item.errorCode && ' · ' + detail.item.errorCode}</p>
              {detail.item.inspectionState === 'ERROR' && <button type="button" className="outline"
                onClick={() => inspect(signal => retryProduct(detail.item.itemId, signal))}>Retry inspection</button>}
              {detail.product && <Thumbnail item={detail.item} eager alt="Satellite preview" />}
              {upload && <p>Available indices · {indices(detail).join(', ')}</p>}
              <a href={libraryLink(detail.item.itemId)}>Inspect package in Data Library</a>
            </>}
            {detail.item.kind !== 'UPLOADED_PRODUCT' && detail.item.inspectionState === 'UNSUPPORTED' && (
              <p role="alert">Unsupported image. Saved in Data Library. Choose another GeoTIFF to continue.</p>
            )}
            {detail.item.kind !== 'UPLOADED_PRODUCT' && detail.item.inspectionState === 'ERROR' && (
              <button type="button" className="outline" onClick={() => inspect(signal => registerImage(detail.item.uploadId, signal))}>
                Retry inspection
              </button>
            )}
          </div>
        )}
      </section>
      {upload && detail && (
        <button type="button" className="primary return-editor" onClick={() => onConfirm(upload, detail, display)}>
          Use this image
        </button>
      )}
    </>
  )
}
