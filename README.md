# Remote Sensing Platform

Compare satellite images from two dates, map changes in vegetation and inspect the bands behind a single pixel. Run the entire workflow locally, from image import to GeoTIFF export.

`Java 21` `Spring Boot` `React` `TypeScript` `PostGIS` `GDAL`

![Split map of the Urla coast showing vegetation indices for two dates and the values at one shared point](docs/images/urla-compare.png)

*Urla, Türkiye · Sentinel-2B · 26 May and 15 June 2025. Contains modified Copernicus Sentinel data 2025.*

[Quick start](#quick-start) · [Try the demo](#try-the-demo) · [Download Urla imagery](#download-urla-imagery) · [Use satellite imagery](#use-satellite-imagery) · [Architecture](#architecture) · [Tests](#tests)

## Quick start

Use Linux with Bash, Git, JDK 21, Node.js 22.12 or later, npm 10 or later, and Docker with Compose. The demo uses a small GeoTIFF from this repository. It runs without GDAL or a satellite download.

**1. Start PostGIS and the API** in one terminal.

```sh
git clone https://github.com/vardareg/remote-sensing-workbench.git
cd remote-sensing-workbench
docker compose up -d --wait database
cd backend
mkdir -p var/artifacts
./mvnw spring-boot:run
```

**2. Start the web app** in a second terminal from the repository root.

```sh
cd frontend
npm ci
IYTE_API_ORIGIN=http://127.0.0.1:8080 npm run dev -- --host 127.0.0.1 --port 5173 --strictPort
```

Open [the workspace](http://127.0.0.1:5173) once the [API health check](http://127.0.0.1:8080/actuator/health) reports `UP`. Keep these local development services on loopback. The API assumes a trusted local user.

## Try the demo

In a third terminal, run this from the repository root.

```sh
node scripts/demo.mjs
```

The [demo script](scripts/demo.mjs) uploads the [4 × 3 sample](backend/src/test/resources/fixtures/green-red-nir.tif), creates a project, runs the normalized difference vegetation index (NDVI) calculation and checks a pixel. Look for **`NDVI at column 2, row 1: 0.199521`**. The script prints the job ID and a command that reads the same result after a restart.

To follow the analysis in the browser, open the new **Vegetation demo** project. To create it yourself, use these steps.

1. Choose **Projects → New project**, give it a name and select **My computer → Choose a local file**.
2. Upload `backend/src/test/resources/fixtures/green-red-nir.tif`. Review the preview and select **Use this image**.
3. In **Basic**, select **NDVI**, then **Create project → Run analysis**. Follow the job in **Activity** and select **Open results**.
4. Select **NDVI** under **Layers**. In **Inspector**, enter longitude `26.625` and latitude `38.32` and press Enter.

The default Mock engine preserves the sample values. At column 2, row 1 the green, red and near-infrared bands read **1006**, **2006** and **3006**. NDVI uses the last two bands.

```text
(NIR − red) / (NIR + red) = (3006 − 2006) / (3006 + 2006) ≈ 0.199521
```

This synthetic raster makes the arithmetic easy to check. The Urla example above uses separate satellite acquisitions.

## Download Urla imagery

To try one scene, download the **[15 June Sentinel-2B ZIP](https://github.com/vardareg/remote-sensing-workbench/releases/download/demo-urla-2025/S2B_MSIL2A_20250615T085559_N0511_R007_T35SMC_20250615T101538.zip)**. To compare dates, download both files in one row. Keep each archive intact. The files are hosted on [GitHub Releases](https://github.com/vardareg/remote-sensing-workbench/releases/tag/demo-urla-2025) and are separate from the source checkout.

| Urla, Türkiye · 2025 | Earlier image | Later image |
| --- | --- | --- |
| Sentinel-2B · tile 35SMC | [26 May · ZIP · 1.09 GB](https://github.com/vardareg/remote-sensing-workbench/releases/download/demo-urla-2025/S2B_MSIL2A_20250526T085559_N0511_R007_T35SMC_20250526T112954.zip) | [15 June · ZIP · 1.06 GB](https://github.com/vardareg/remote-sensing-workbench/releases/download/demo-urla-2025/S2B_MSIL2A_20250615T085559_N0511_R007_T35SMC_20250615T101538.zip) |
| Landsat · path 181, row 033 | [Landsat 8 · 8 Sep · TAR · 923 MB](https://github.com/vardareg/remote-sensing-workbench/releases/download/demo-urla-2025/LC08_L2SP_181033_20250908_20250919_02_T1.tar) | [Landsat 9 · 16 Sep · TAR · 863 MB](https://github.com/vardareg/remote-sensing-workbench/releases/download/demo-urla-2025/LC09_L2SP_181033_20250916_20250917_02_T1.tar) |

[Two-page field guide](https://github.com/vardareg/remote-sensing-workbench/releases/download/demo-urla-2025/Demo-Guide.pdf) · [Data sources](https://github.com/vardareg/remote-sensing-workbench/releases/download/demo-urla-2025/DATA-SOURCES.md) · [SHA-256 checksums](https://github.com/vardareg/remote-sensing-workbench/releases/download/demo-urla-2025/SHA256SUMS)

Copernicus Sentinel data 2025. Landsat imagery courtesy of the U.S. Geological Survey.

## Use satellite imagery

Install GDAL 3.13 with `gdalinfo`, `gdal_translate`, `gdalwarp` and the relevant raster drivers, including JP2OpenJPEG for Sentinel-2. If the executables are outside `/usr/bin`, set `IYTE_GDAL_BIN` to their directory before starting the backend.

| Input | Package | Working grid |
| --- | --- | --- |
| Sentinel-2 L2A | Original single-tile compact SAFE ZIP | 10 or 20 m |
| Landsat 8 or 9 | Original Collection 2 Level-2 TAR | 30 m |

1. Open **Data Library → Upload → Choose a satellite package** and keep the tab open during transfer. Choose an [Urla archive](#download-urla-imagery) or your own file. Allow disk space for the original, the prepared area and the results.
2. Wait for **Package ready**. For a comparison, upload the second archive too. Select **Start analysis project**. For a pair, start with the earlier image and use **Add second date** to choose the later one.
3. For the Urla examples, select **Region** and enter **West 465320**, **South 4238420**, **East 471320**, **North 4244420** (EPSG:32635). Select **NDVI** and **NDWI**, choose **Lightweight** and run the analysis.
4. In **Results → Compare**, drag the divider and inspect a point on both layers. Check the quality masks before interpreting a difference.

Basic and Advanced share one draft. In Advanced, the two branches let you trace each index back to its source image before computing the difference.

![Advanced workflow connecting satellite readers, preparation stages, spectral indices and change calculations](docs/images/urla-workflow.png)

*Workflow for the Urla comparison. Contains modified Copernicus Sentinel data 2025.*

## Architecture

```mermaid
flowchart TD
    UI[React and TypeScript workspace] --> API[Spring Boot API]
    API --> DB[(PostgreSQL and PostGIS)]
    API --> Queue[Job queue]
    Queue --> Workers[Raster workers]
    Workers --> GDAL[GDAL command-line tools]
    Workers --> Files[(Local artifact storage)]
    API --> Files
```

- The [web client](frontend/src) edits a workflow, tracks jobs and renders results. A run records the draft version used for that analysis.
- The [backend](backend/src/main/java/tr/edu/iyte/gradplatform) coordinates execution and serves saved outputs. The [database migrations](backend/src/main/resources/db/migration) define the persistent records.
- PostGIS stores project and job data. Raster files live under `backend/var/artifacts` by default. Keep the database volume and artifact directory together when moving an installation.

Stop the two application processes with Ctrl+C and run `docker compose stop database` from the root. Repeat the start commands to resume. To change database settings, match `POSTGRES_PORT`, `POSTGRES_USER` and `POSTGRES_PASSWORD` in [Compose](compose.yaml) with `IYTE_DB_URL`, `IYTE_DB_USER` and `IYTE_DB_PASSWORD` in the [backend](backend/src/main/resources/application.yaml). The default database port is `15432`.

## Tests

Run the [verification script](scripts/verify.sh) from the root. It starts a disposable PostGIS container, picks a free loopback port, isolates test artifacts and runs Maven verification, frontend lint, unit tests and the production build.

```sh
./scripts/verify.sh
```

Use `./scripts/verify.sh -Dworkbench.gdal=true` to include the native GDAL checks with synthetic inputs. Neither command downloads satellite scenes.

For browser checks, start the API against a disposable development database first. The guided workflow creates sample projects.

```sh
cd frontend
npx playwright install chromium
export IYTE_API_ORIGIN=http://127.0.0.1:8080
npm run test:guided
npm run test:results
```
