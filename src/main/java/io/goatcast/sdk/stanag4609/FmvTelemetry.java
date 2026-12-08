package io.goatcast.sdk.stanag4609;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable decoded telemetry frame from a NATO STANAG 4609 / MISB ST 0601 + ST 0102 + ST 0903
 * KLV packet (or hydrated from a GOAT {@code goat.fmv.telemetry.v1} JSON message).
 */
public final class FmvTelemetry {

    /** Geo-projected MISB ST 0903 Video Moving Target Indicator (VMTI) detection. */
    public static final class VmtiTarget {
        public final int targetId;
        public final double lat;
        public final double lon;
        public final double altHaeM;
        public final int pixelCol;
        public final int pixelRow;
        public final int confidence;
        public final int priority;

        public VmtiTarget(
                int targetId, double lat, double lon, double altHaeM,
                int pixelCol, int pixelRow, int confidence, int priority) {
            this.targetId = targetId;
            this.lat = lat;
            this.lon = lon;
            this.altHaeM = altHaeM;
            this.pixelCol = pixelCol;
            this.pixelRow = pixelRow;
            this.confidence = confidence;
            this.priority = priority;
        }

        public JSONObject toJson() {
            return new JSONObject()
                    .put("targetId", targetId)
                    .put("lat", lat)
                    .put("lon", lon)
                    .put("altHaeM", Double.isFinite(altHaeM) ? altHaeM : 0.0)
                    .put("pixelCol", pixelCol)
                    .put("pixelRow", pixelRow)
                    .put("confidence", confidence)
                    .put("priority", priority);
        }
    }

    public final String streamId;
    public final int programNumber;
    public final long utcEpochMs;
    public final long precisionTimestampUs;
    public final long pts90k;
    private final byte[] rawKlvBytes;

    public final String missionId;
    public final String tailNumber;
    public final String designation;
    public final String callsign;
    public final String sensorName;
    public final String classification;
    public final String countryCoding;
    public final String caveats;

    public final double sensorLat;
    public final double sensorLon;
    public final double altMslM;
    public final double altHaeM;
    public final double altAglM;
    public final double headingDeg;
    public final double pitchDeg;
    public final double rollDeg;
    public final double groundSpeedMps;
    public final double trueAirspeedMps;

    public final double hfovDeg;
    public final double vfovDeg;
    public final double relAzDeg;
    public final double relElDeg;
    public final double relRollDeg;
    public final double slantRangeM;
    public final double targetWidthM;

    public final double centerLat;
    public final double centerLon;
    public final double centerElevMslM;
    public final double[] cornerLats; // length 4 (Top-Left, Top-Right, Bottom-Right, Bottom-Left) or null
    public final double[] cornerLons; // length 4 or null
    public final boolean cornersComputedByRayCast;

    public final List<VmtiTarget> vmtiTargets;
    public final Map<String, String> klvTags;

    public FmvTelemetry(
            String streamId,
            int programNumber,
            long utcEpochMs,
            long precisionTimestampUs,
            long pts90k,
            String missionId,
            String tailNumber,
            String designation,
            String callsign,
            String sensorName,
            String classification,
            String countryCoding,
            String caveats,
            double sensorLat,
            double sensorLon,
            double altMslM,
            double altHaeM,
            double altAglM,
            double headingDeg,
            double pitchDeg,
            double rollDeg,
            double groundSpeedMps,
            double trueAirspeedMps,
            double hfovDeg,
            double vfovDeg,
            double relAzDeg,
            double relElDeg,
            double relRollDeg,
            double slantRangeM,
            double targetWidthM,
            double centerLat,
            double centerLon,
            double centerElevMslM,
            double[] cornerLats,
            double[] cornerLons,
            boolean cornersComputedByRayCast,
            List<VmtiTarget> vmtiTargets,
            Map<String, String> klvTags,
            byte[] rawKlvBytes) {
        this.streamId = streamId;
        this.programNumber = programNumber;
        this.utcEpochMs = utcEpochMs;
        this.precisionTimestampUs = precisionTimestampUs > 0
                ? precisionTimestampUs
                : (utcEpochMs > 0 ? utcEpochMs * 1000L : System.currentTimeMillis() * 1000L);
        this.pts90k = pts90k;
        this.rawKlvBytes = rawKlvBytes != null ? rawKlvBytes.clone() : null;
        this.missionId = missionId;
        this.tailNumber = tailNumber;
        this.designation = designation;
        this.callsign = callsign;
        this.sensorName = sensorName;
        this.classification = classification;
        this.countryCoding = countryCoding;
        this.caveats = caveats;
        this.sensorLat = sensorLat;
        this.sensorLon = sensorLon;
        this.altMslM = altMslM;
        this.altHaeM = altHaeM;
        this.altAglM = altAglM;
        this.headingDeg = headingDeg;
        this.pitchDeg = pitchDeg;
        this.rollDeg = rollDeg;
        this.groundSpeedMps = groundSpeedMps;
        this.trueAirspeedMps = trueAirspeedMps;
        this.hfovDeg = hfovDeg;
        this.vfovDeg = vfovDeg;
        this.relAzDeg = relAzDeg;
        this.relElDeg = relElDeg;
        this.relRollDeg = relRollDeg;
        this.slantRangeM = slantRangeM;
        this.targetWidthM = targetWidthM;
        this.centerLat = centerLat;
        this.centerLon = centerLon;
        this.centerElevMslM = centerElevMslM;
        this.cornerLats = cornerLats != null ? cornerLats.clone() : null;
        this.cornerLons = cornerLons != null ? cornerLons.clone() : null;
        this.cornersComputedByRayCast = cornersComputedByRayCast;
        this.vmtiTargets = vmtiTargets != null ? List.copyOf(vmtiTargets) : List.of();
        this.klvTags = klvTags != null
                ? Collections.unmodifiableMap(new LinkedHashMap<>(klvTags))
                : Map.of();
    }

    public boolean hasValidOwnshipPosition() {
        return Double.isFinite(sensorLat) && Double.isFinite(sensorLon)
                && Math.abs(sensorLat) <= 90.0 && Math.abs(sensorLon) <= 180.0
                && !(Math.abs(sensorLat) < 1e-6 && Math.abs(sensorLon) < 1e-6);
    }

    public boolean hasValidFrameCenter() {
        return Double.isFinite(centerLat) && Double.isFinite(centerLon)
                && Math.abs(centerLat) <= 90.0 && Math.abs(centerLon) <= 180.0
                && !(Math.abs(centerLat) < 1e-6 && Math.abs(centerLon) < 1e-6);
    }

    public boolean hasValidFootprintCorners() {
        if (cornerLats == null || cornerLons == null || cornerLats.length != 4 || cornerLons.length != 4) {
            return false;
        }
        for (int i = 0; i < 4; i++) {
            if (!Double.isFinite(cornerLats[i]) || !Double.isFinite(cornerLons[i])
                    || Math.abs(cornerLats[i]) > 90.0 || Math.abs(cornerLons[i]) > 180.0) {
                return false;
            }
        }
        return true;
    }

    public double effectiveAltM() {
        if (Double.isFinite(altMslM)) return altMslM;
        if (Double.isFinite(altHaeM)) return altHaeM;
        if (Double.isFinite(altAglM)) return altAglM;
        return 0.0;
    }

    public String displayCallsign() {
        if (callsign != null && !callsign.isBlank()) return callsign;
        if (tailNumber != null && !tailNumber.isBlank()) return tailNumber;
        if (missionId != null && !missionId.isBlank()) return missionId;
        return streamId;
    }

    public byte[] rawKlvBytes() {
        return rawKlvBytes != null ? rawKlvBytes.clone() : null;
    }

    public boolean hasRawKlvBytes() {
        return rawKlvBytes != null && rawKlvBytes.length > 0;
    }

    /**
     * Hydrates an {@link FmvTelemetry} snapshot from a GOAT {@code goat.fmv.telemetry.v1} JSON payload.
     */
    public static FmvTelemetry fromGoatTelemetryJson(JSONObject root) {
        if (root == null) return null;
        String uasId = root.optString("uas_id", "UAS");
        long precisionUs = root.optLong("precision_timestamp_us", System.currentTimeMillis() * 1000L);
        long pts90k = root.optLong("pts_90khz", 0L);
        String missionId = root.optString("mission_id", null);
        String tailNumber = root.optString("tail_number", null);
        String designation = root.optString("designation", null);

        JSONObject plat = root.optJSONObject("platform");
        double sLat = plat != null ? plat.optDouble("lat_deg", Double.NaN) : Double.NaN;
        double sLon = plat != null ? plat.optDouble("lon_deg", Double.NaN) : Double.NaN;
        double altHae = plat != null ? plat.optDouble("alt_hae_m", Double.NaN) : Double.NaN;
        double altMsl = plat != null ? plat.optDouble("alt_msl_m", Double.NaN) : Double.NaN;
        double altAgl = plat != null ? plat.optDouble("alt_agl_m", Double.NaN) : Double.NaN;
        double hdg = plat != null ? plat.optDouble("heading_deg", Double.NaN) : Double.NaN;
        double pitch = plat != null ? plat.optDouble("pitch_deg", Double.NaN) : Double.NaN;
        double roll = plat != null ? plat.optDouble("roll_deg", Double.NaN) : Double.NaN;
        double gs = plat != null ? plat.optDouble("ground_speed_mps", Double.NaN) : Double.NaN;
        double tas = plat != null ? plat.optDouble("true_airspeed_mps", Double.NaN) : Double.NaN;

        JSONObject sens = root.optJSONObject("sensor");
        double relAz = sens != null ? sens.optDouble("rel_azimuth_deg", Double.NaN) : Double.NaN;
        double relEl = sens != null ? sens.optDouble("rel_elevation_deg", Double.NaN) : Double.NaN;
        double relRoll = sens != null ? sens.optDouble("rel_roll_deg", Double.NaN) : Double.NaN;
        double hfov = sens != null ? sens.optDouble("hfov_deg", Double.NaN) : Double.NaN;
        double vfov = sens != null ? sens.optDouble("vfov_deg", Double.NaN) : Double.NaN;
        double slant = sens != null ? sens.optDouble("slant_range_m", Double.NaN) : Double.NaN;
        String sensorName = sens != null ? sens.optString("sensor_name", null) : null;

        JSONObject fp = root.optJSONObject("footprint");
        double cLat = fp != null ? fp.optDouble("center_lat_deg", Double.NaN) : Double.NaN;
        double cLon = fp != null ? fp.optDouble("center_lon_deg", Double.NaN) : Double.NaN;
        double cMsl = fp != null ? fp.optDouble("center_elev_msl_m", Double.NaN) : Double.NaN;
        double[] cLats = null;
        double[] cLons = null;
        boolean rayCast = false;
        if (fp != null) {
            JSONArray jaLat = fp.optJSONArray("corner_lats");
            JSONArray jaLon = fp.optJSONArray("corner_lons");
            if (jaLat != null && jaLon != null && jaLat.length() == 4 && jaLon.length() == 4) {
                cLats = new double[4];
                cLons = new double[4];
                for (int i = 0; i < 4; i++) {
                    cLats[i] = jaLat.optDouble(i, Double.NaN);
                    cLons[i] = jaLon.optDouble(i, Double.NaN);
                }
            }
            rayCast = "SKYLORD_TERRAIN_RAYCAST".equalsIgnoreCase(fp.optString("elevation_source"))
                    || "TERRAIN_RAYCAST".equalsIgnoreCase(fp.optString("elevation_source"));
        }

        JSONObject sec = root.optJSONObject("security");
        String cls = sec != null ? sec.optString("classification", null) : null;
        String cc = sec != null ? sec.optString("country_coding", null) : null;
        String cav = sec != null ? sec.optString("caveats", null) : null;

        List<VmtiTarget> vmtiList = new ArrayList<>();
        JSONArray va = root.optJSONArray("vmti_targets");
        if (va != null) {
            for (int i = 0; i < va.length(); i++) {
                JSONObject to = va.optJSONObject(i);
                if (to != null) {
                    vmtiList.add(new VmtiTarget(
                            to.optInt("targetId", i + 1),
                            to.optDouble("lat", Double.NaN),
                            to.optDouble("lon", Double.NaN),
                            to.optDouble("altHaeM", 0.0),
                            to.optInt("pixelCol", -1),
                            to.optInt("pixelRow", -1),
                            to.optInt("confidence", 80),
                            to.optInt("priority", 1)));
                }
            }
        }

        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("Schema", root.optString("schema", "goat.fmv.telemetry.v1"));
        tags.put("UAS ID", uasId);
        if (missionId != null) tags.put("MissionId", missionId);
        if (cls != null) tags.put("SecurityClassification", cls);

        return new FmvTelemetry(
                uasId, 1, precisionUs / 1000L, precisionUs, pts90k,
                missionId, tailNumber, designation, uasId, sensorName,
                cls, cc, cav,
                sLat, sLon, altMsl, altHae, altAgl, hdg, pitch, roll, gs, tas,
                hfov, vfov, relAz, relEl, relRoll, slant, Double.NaN,
                cLat, cLon, cMsl, cLats, cLons, rayCast, vmtiList, tags, null);
    }
}
