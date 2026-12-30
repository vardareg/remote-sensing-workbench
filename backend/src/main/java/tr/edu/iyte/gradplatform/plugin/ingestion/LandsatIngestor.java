package tr.edu.iyte.gradplatform.plugin.ingestion;

import org.springframework.stereotype.Component;

import tr.edu.iyte.gradplatform.artifact.SatelliteWindows;

@Component
public final class LandsatIngestor extends SatelliteIngestor {
    public static final String ID = "landsat-c2-l2";

    public LandsatIngestor(SatelliteWindows windows) {
        super(windows, ID, "Landsat 8/9 Collection 2 Level-2",
                "Read selected 30 m surface reflectance bands, QA_PIXEL and QA_RADSAT.",
                2);
    }
}
