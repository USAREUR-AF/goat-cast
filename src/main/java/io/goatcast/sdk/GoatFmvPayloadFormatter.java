package io.goatcast.sdk;

import io.goatcast.sdk.stanag4609.FmvTelemetry;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;

/**
 * Pure-Java key-expression and JSON payload formatter for the GOAT STANAG 4609 FMV
 * publishing architecture (Pattern 3: Split Hierarchical Keys with version-first
 * {@code v1}, entity-last {@code <uas-id>}, and {@code volatile/} prefix ahead
 * of {@code <anchor>}).
 */
public final class GoatFmvPayloadFormatter {

    public static final String SCHEMA_GOAT_FMV_TELEMETRY_V1 = "goat.fmv.telemetry.v1";
    public static final String SCHEMA_ATTEST_FEEDS_V1 = "attest/schema/feeds/v1";
    public static final String DEFAULT_ANCHOR = "usareur-af/g6";
    public static final String DEFAULT_SITE = "goat-cast";
    public static final String DEFAULT_WEBRTC_TEMPLATE = "UAS-{uas_id}";

    private GoatFmvPayloadFormatter() {}

    public static String sanitizeAnchor(String rawAnchor) {
        if (rawAnchor == null) {
            return DEFAULT_ANCHOR;
        }
        String s = rawAnchor.trim();
        if (s.startsWith("volatile/")) {
            s = s.substring("volatile/".length());
        }
        StringBuilder sb = new StringBuilder(s.length());
        boolean prevSlash = true;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '/' || c == '\\') {
                if (!prevSlash) {
                    sb.append('/');
                    prevSlash = true;
                }
            } else if (c == '*' || c == '?' || c == '$' || c == '#' || Character.isWhitespace(c)) {
                sb.append('-');
                prevSlash = false;
            } else if (c >= 0x21 && c <= 0x7E) {
                sb.append(c);
                prevSlash = false;
            }
        }
        while (sb.length() > 0 && sb.charAt(sb.length() - 1) == '/') {
            sb.setLength(sb.length() - 1);
        }
        String cleaned = sb.toString();
        while (cleaned.startsWith("volatile/")) {
            cleaned = cleaned.substring("volatile/".length());
        }
        return cleaned.isEmpty() ? DEFAULT_ANCHOR : cleaned;
    }

    public static String sanitizeSegment(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String trimmed = raw.trim();
        StringBuilder sb = new StringBuilder(trimmed.length());
        boolean prevDash = false;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            boolean safe = (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '_' || c == '.';
            if (safe) {
                sb.append(c);
                prevDash = false;
            } else if (!prevDash && sb.length() > 0) {
                sb.append('-');
                prevDash = true;
            }
        }
        while (sb.length() > 0 && sb.charAt(sb.length() - 1) == '-') {
            sb.setLength(sb.length() - 1);
        }
        return sb.length() == 0 ? fallback : sb.toString();
    }

    public static String sanitizeUasId(String rawUasId) {
        return sanitizeSegment(rawUasId, "UAS-UNKNOWN");
    }

    public static String sanitizeSite(String rawSite) {
        return sanitizeSegment(rawSite, DEFAULT_SITE);
    }

    public static String resolveUasId(FmvTelemetry snap, String uasIdOverride, String fallbackStreamId) {
        if (uasIdOverride != null && !uasIdOverride.isBlank()) {
            return sanitizeUasId(uasIdOverride);
        }
        if (snap != null) {
            String disp = snap.displayCallsign();
            if (disp != null && !disp.isBlank()) {
                return sanitizeUasId(disp);
            }
        }
        return sanitizeUasId(fallbackStreamId);
    }

    /** {@code <anchor>/presence/<uas-id>} liveliness token key. */
    public static String presenceKey(String anchor, String uasId) {
        return sanitizeAnchor(anchor) + "/presence/" + sanitizeUasId(uasId);
    }

    /** {@code <anchor>/fmv/state/v1/<uas-id>} persisted 1-10 Hz COP state key. */
    public static String copStateKey(String anchor, String uasId) {
        return sanitizeAnchor(anchor) + "/fmv/state/v1/" + sanitizeUasId(uasId);
    }

    /** {@code volatile/<anchor>/stream/fmv/telemetry/v1/<uas-id>} 30 Hz telemetry key. */
    public static String volatileTelemetryKey(String anchor, String uasId) {
        return "volatile/" + sanitizeAnchor(anchor) + "/stream/fmv/telemetry/v1/" + sanitizeUasId(uasId);
    }

    /** {@code volatile/<anchor>/stream/fmv/klv/v1/<uas-id>} 30 Hz raw BER-TLV KLV key. */
    public static String volatileKlvKey(String anchor, String uasId) {
        return "volatile/" + sanitizeAnchor(anchor) + "/stream/fmv/klv/v1/" + sanitizeUasId(uasId);
    }

    /** {@code volatile/<anchor>/stream/fmv/ts/v1/<uas-id>} AU-batched MPEG-TS video key. */
    public static String volatileTsKey(String anchor, String uasId) {
        return "volatile/" + sanitizeAnchor(anchor) + "/stream/fmv/ts/v1/" + sanitizeUasId(uasId);
    }

    /** {@code attest/queryable/feeds/<site>/<uas-id>} feed catalog advertisement key. */
    public static String feedCatalogKey(String site, String uasId) {
        return "attest/queryable/feeds/" + sanitizeSite(site) + "/" + sanitizeUasId(uasId);
    }

    public static String resolveWebrtcPath(String template, String uasId) {
        String cleanUas = sanitizeUasId(uasId);
        String tpl = (template == null || template.isBlank()) ? DEFAULT_WEBRTC_TEMPLATE : template.trim();
        String resolved = tpl
                .replace("{uas_id}", cleanUas)
                .replace("{callsign}", cleanUas)
                .replace("<uas-id>", cleanUas);
        while (resolved.startsWith("/")) {
            resolved = resolved.substring(1);
        }
        return resolved.isEmpty() ? ("UAS-" + cleanUas) : resolved;
    }

    public static byte[] formatTelemetryJsonBytes(
            FmvTelemetry snap,
            String uasId,
            long frameIndex,
            double streamTimeSec,
            String webrtcPathTemplate,
            String stanagUdpUri) {
        return formatTelemetryJson(snap, uasId, frameIndex, streamTimeSec, webrtcPathTemplate, stanagUdpUri)
                .toString()
                .getBytes(StandardCharsets.UTF_8);
    }

    public static JSONObject formatTelemetryJson(
            FmvTelemetry snap,
            String uasId,
            long frameIndex,
            double streamTimeSec,
            String webrtcPathTemplate,
            String stanagUdpUri) {
        String cleanUas = sanitizeUasId(uasId != null ? uasId : resolveUasId(snap, null, null));
        long pts90k = snap != null && snap.pts90k >= 0 ? snap.pts90k : 0L;
        long ptsUs = (pts90k * 100L) / 9L;
        long precisionUs = snap != null && snap.precisionTimestampUs > 0
                ? snap.precisionTimestampUs
                : System.currentTimeMillis() * 1000L;

        JSONObject root = new JSONObject();
        root.put("schema", SCHEMA_GOAT_FMV_TELEMETRY_V1);
        root.put("uas_id", cleanUas);
        root.put("frame_index", Math.max(0L, frameIndex));
        root.put("precision_timestamp_us", precisionUs);
        root.put("pts_us", ptsUs);
        root.put("pts_90khz", pts90k);
        root.put("sim_time_s", round(streamTimeSec, 3));

        if (snap != null) {
            if (snap.missionId != null && !snap.missionId.isBlank()) {
                root.put("mission_id", snap.missionId);
            }
            if (snap.tailNumber != null && !snap.tailNumber.isBlank()) {
                root.put("tail_number", snap.tailNumber);
            }
            if (snap.designation != null && !snap.designation.isBlank()) {
                root.put("designation", snap.designation);
            }
        }

        JSONObject platform = new JSONObject();
        double lat = snap != null && Double.isFinite(snap.sensorLat) ? snap.sensorLat : 0.0;
        double lon = snap != null && Double.isFinite(snap.sensorLon) ? snap.sensorLon : 0.0;
        double altHae = snap != null && Double.isFinite(snap.altHaeM)
                ? snap.altHaeM
                : (snap != null && Double.isFinite(snap.altMslM) ? snap.altMslM : 0.0);
        double altMsl = snap != null && Double.isFinite(snap.altMslM) ? snap.altMslM : altHae;
        double altAgl = snap != null && Double.isFinite(snap.altAglM) ? snap.altAglM : 0.0;
        double heading = snap != null && Double.isFinite(snap.headingDeg) ? normalizeAzimuth(snap.headingDeg) : 0.0;
        double pitch = snap != null && Double.isFinite(snap.pitchDeg) ? snap.pitchDeg : 0.0;
        double roll = snap != null && Double.isFinite(snap.rollDeg) ? snap.rollDeg : 0.0;
        double gs = snap != null && Double.isFinite(snap.groundSpeedMps) ? snap.groundSpeedMps : 0.0;
        double tas = snap != null && Double.isFinite(snap.trueAirspeedMps) ? snap.trueAirspeedMps : gs;
        double course = extractOptionalKlvDouble(snap != null ? snap.klvTags : null, "PlatformCourseAngle", heading);
        double vspeed = extractOptionalKlvDouble(snap != null ? snap.klvTags : null, "PlatformVerticalSpeed", 0.0);

        platform.put("lat_deg", round(lat, 6));
        platform.put("lon_deg", round(lon, 6));
        platform.put("alt_hae_m", round(altHae, 2));
        platform.put("alt_msl_m", round(altMsl, 2));
        platform.put("alt_agl_m", round(altAgl, 2));
        platform.put("heading_deg", round(heading, 2));
        platform.put("course_deg", round(normalizeAzimuth(course), 2));
        platform.put("pitch_deg", round(pitch, 2));
        platform.put("roll_deg", round(roll, 2));
        platform.put("ground_speed_mps", round(gs, 2));
        platform.put("true_airspeed_mps", round(tas, 2));
        platform.put("vertical_speed_mps", round(vspeed, 2));
        root.put("platform", platform);

        JSONObject sensor = new JSONObject();
        double relAz = snap != null && Double.isFinite(snap.relAzDeg) ? snap.relAzDeg : 0.0;
        double relEl = snap != null && Double.isFinite(snap.relElDeg) ? snap.relElDeg : 0.0;
        double relRoll = snap != null && Double.isFinite(snap.relRollDeg) ? snap.relRollDeg : 0.0;
        double hfov = snap != null && Double.isFinite(snap.hfovDeg) ? snap.hfovDeg : 0.0;
        double vfov = snap != null && Double.isFinite(snap.vfovDeg) ? snap.vfovDeg : 0.0;
        double slantRange = snap != null && Double.isFinite(snap.slantRangeM) ? snap.slantRangeM : 0.0;
        double targetWidth = snap != null && Double.isFinite(snap.targetWidthM) ? snap.targetWidthM : 0.0;
        double lookAzTrue = normalizeAzimuth(heading + relAz);
        double lookDepression = -(pitch + relEl);
        double gsdM = 0.0;
        if (targetWidth > 0.0) {
            gsdM = targetWidth / 1920.0;
        } else if (slantRange > 0.0 && hfov > 0.0 && hfov < 179.0) {
            double widthM = 2.0 * slantRange * Math.tan(Math.toRadians(hfov * 0.5));
            gsdM = widthM / 1920.0;
        }
        boolean hasCenter = snap != null && snap.hasValidFrameCenter();

        sensor.put("rel_azimuth_deg", round(relAz, 2));
        sensor.put("rel_elevation_deg", round(relEl, 2));
        sensor.put("rel_roll_deg", round(relRoll, 2));
        sensor.put("hfov_deg", round(hfov, 2));
        sensor.put("vfov_deg", round(vfov, 2));
        sensor.put("look_azimuth_true_deg", round(lookAzTrue, 2));
        sensor.put("look_depression_deg", round(lookDepression, 2));
        sensor.put("slant_range_m", round(slantRange, 2));
        sensor.put("horizontal_gsd_m", round(gsdM, 3));
        sensor.put("gimbal_tracking", hasCenter);
        sensor.put("gimbal_locked", hasCenter);
        if (snap != null && snap.sensorName != null && !snap.sensorName.isBlank()) {
            sensor.put("sensor_name", snap.sensorName);
        }
        root.put("sensor", sensor);

        JSONObject footprint = new JSONObject();
        double centerLat = hasCenter ? snap.centerLat : lat;
        double centerLon = hasCenter ? snap.centerLon : lon;
        double centerMsl = snap != null && Double.isFinite(snap.centerElevMslM) ? snap.centerElevMslM : 0.0;
        double geoidOffset = (snap != null && Double.isFinite(snap.altHaeM) && Double.isFinite(snap.altMslM))
                ? (snap.altHaeM - snap.altMslM) : 0.0;
        double centerHae = centerMsl + geoidOffset;

        footprint.put("center_lat_deg", round(centerLat, 6));
        footprint.put("center_lon_deg", round(centerLon, 6));
        footprint.put("center_elev_hae_m", round(centerHae, 2));
        footprint.put("center_elev_msl_m", round(centerMsl, 2));

        JSONArray cornerLats = new JSONArray();
        JSONArray cornerLons = new JSONArray();
        if (snap != null && snap.hasValidFootprintCorners()) {
            for (int i = 0; i < 4; i++) {
                cornerLats.put(round(snap.cornerLats[i], 6));
                cornerLons.put(round(snap.cornerLons[i], 6));
            }
        }
        footprint.put("corner_lats", cornerLats);
        footprint.put("corner_lons", cornerLons);
        footprint.put("horizon_clamped", lookDepression < 0.5 && snap != null && snap.cornersComputedByRayCast);
        footprint.put("elevation_source",
                snap != null && snap.cornersComputedByRayCast ? "TERRAIN_RAYCAST" : "MISB_ST0601_CORNERS");
        root.put("footprint", footprint);

        JSONObject streams = new JSONObject();
        streams.put("webrtc_path", resolveWebrtcPath(webrtcPathTemplate, cleanUas));
        if (stanagUdpUri != null && !stanagUdpUri.isBlank()) {
            streams.put("stanag_udp_uri", stanagUdpUri.trim());
        }
        root.put("streams", streams);

        if (snap != null) {
            if ((snap.classification != null && !snap.classification.isBlank())
                    || (snap.countryCoding != null && !snap.countryCoding.isBlank())
                    || (snap.caveats != null && !snap.caveats.isBlank())) {
                JSONObject sec = new JSONObject();
                if (snap.classification != null && !snap.classification.isBlank()) {
                    sec.put("classification", snap.classification);
                }
                if (snap.countryCoding != null && !snap.countryCoding.isBlank()) {
                    sec.put("country_coding", snap.countryCoding);
                }
                if (snap.caveats != null && !snap.caveats.isBlank()) {
                    sec.put("caveats", snap.caveats);
                }
                root.put("security", sec);
            }
            if (snap.vmtiTargets != null && !snap.vmtiTargets.isEmpty()) {
                JSONArray vmti = new JSONArray();
                for (FmvTelemetry.VmtiTarget t : snap.vmtiTargets) {
                    vmti.put(t.toJson());
                }
                root.put("vmti_targets", vmti);
            }
        }

        return root;
    }

    public static byte[] formatFeedCatalogJsonBytes(
            FmvTelemetry snap,
            String anchor,
            String site,
            String uasId,
            String webrtcPathTemplate,
            String stanagUdpUri) {
        String cleanAnchor = sanitizeAnchor(anchor);
        String cleanSite = sanitizeSite(site);
        String cleanUas = sanitizeUasId(uasId != null ? uasId : resolveUasId(snap, null, null));
        String webrtcPath = resolveWebrtcPath(webrtcPathTemplate, cleanUas);

        JSONObject root = new JSONObject();
        root.put("schema", SCHEMA_ATTEST_FEEDS_V1);
        root.put("feed_id", cleanSite + "/" + cleanUas);
        root.put("site", cleanSite);
        root.put("uas_id", cleanUas);
        root.put("kind", "FMV_STANAG_4609");
        root.put("status", "LIVE");
        root.put("updated_at", Instant.now().toString());
        root.put("webrtc_path", webrtcPath);
        root.put("presence_key", presenceKey(cleanAnchor, cleanUas));
        root.put("state_key", copStateKey(cleanAnchor, cleanUas));
        root.put("telemetry_key", volatileTelemetryKey(cleanAnchor, cleanUas));
        root.put("klv_key", volatileKlvKey(cleanAnchor, cleanUas));
        root.put("ts_key", volatileTsKey(cleanAnchor, cleanUas));

        if (stanagUdpUri != null && !stanagUdpUri.isBlank()) {
            root.put("stanag_udp_uri", stanagUdpUri.trim());
        }
        if (snap != null && snap.hasValidOwnshipPosition()) {
            root.put("lat_deg", round(snap.sensorLat, 6));
            root.put("lon_deg", round(snap.sensorLon, 6));
        }
        return root.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static double normalizeAzimuth(double deg) {
        if (!Double.isFinite(deg)) return 0.0;
        double m = deg % 360.0;
        return m < 0.0 ? m + 360.0 : m;
    }

    private static double extractOptionalKlvDouble(Map<String, String> tags, String keyFragment, double fallback) {
        if (tags == null || tags.isEmpty()) return fallback;
        for (Map.Entry<String, String> e : tags.entrySet()) {
            String k = e.getKey();
            if (k != null && k.contains(keyFragment)) {
                String raw = e.getValue();
                if (raw == null) continue;
                StringBuilder num = new StringBuilder();
                for (int i = 0; i < raw.length(); i++) {
                    char c = raw.charAt(i);
                    if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.') {
                        num.append(c);
                    } else if (num.length() > 0) {
                        break;
                    }
                }
                if (num.length() > 0) {
                    try {
                        double v = Double.parseDouble(num.toString());
                        if (Double.isFinite(v)) return v;
                    } catch (NumberFormatException ignored) {}
                }
            }
        }
        return fallback;
    }

    private static double round(double val, int decimals) {
        if (!Double.isFinite(val)) return 0.0;
        double scale = Math.pow(10.0, decimals);
        return Math.round(val * scale) / scale;
    }
}
