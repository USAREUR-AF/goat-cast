package io.goatcast.sdk.stanag4609;

/**
 * Optional terrain elevation lookup hook (MSL meters at WGS-84 latitude/longitude)
 * used by {@link FmvFootprintProjector} when projecting camera boresights and 4-corner
 * footprints for STANAG 4609 streams that omit explicit MISB ST 0601 corner tags.
 */
@FunctionalInterface
public interface TerrainElevationProvider {

    /** Default provider assuming sea-level (0 m MSL) terrain when no DEM/DTED source is attached. */
    TerrainElevationProvider SEA_LEVEL = (latDeg, lonDeg) -> 0.0;

    /**
     * Returns terrain elevation in meters above Mean Sea Level (MSL), or {@link Double#NaN}
     * if unavailable at the given coordinate.
     */
    double elevationMetersMsl(double latDeg, double lonDeg);
}
