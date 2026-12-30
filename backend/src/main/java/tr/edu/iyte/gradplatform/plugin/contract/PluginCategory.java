package tr.edu.iyte.gradplatform.plugin.contract;

public enum PluginCategory {
    DATA_INGESTOR,
    PROCESSING_ENGINE,
    ANALYSIS_TOOL;

    public boolean matches(Plugin plugin) {
        return switch (this) {
            case DATA_INGESTOR -> plugin instanceof DataIngestor;
            case PROCESSING_ENGINE -> plugin instanceof ProcessingEngine;
            case ANALYSIS_TOOL -> plugin instanceof AnalysisTool;
        };
    }
}
