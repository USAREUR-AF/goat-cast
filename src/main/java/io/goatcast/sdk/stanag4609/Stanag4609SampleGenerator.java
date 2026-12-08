package io.goatcast.sdk.stanag4609;

import org.jmisb.api.klv.st0102.Classification;
import org.jmisb.api.klv.st0102.CountryCodingMethod;
import org.jmisb.api.klv.st0102.ISecurityMetadataValue;
import org.jmisb.api.klv.st0102.ST0102Version;
import org.jmisb.api.klv.st0102.SecurityMetadataKey;
import org.jmisb.api.klv.st0102.SecurityMetadataString;
import org.jmisb.api.klv.st0102.localset.CcMethod;
import org.jmisb.api.klv.st0102.localset.ClassificationLocal;
import org.jmisb.api.klv.st0102.localset.SecurityMetadataLocalSet;
import org.jmisb.api.klv.st0601.FrameCenterElevation;
import org.jmisb.api.klv.st0601.FrameCenterLatitude;
import org.jmisb.api.klv.st0601.FrameCenterLongitude;
import org.jmisb.api.klv.st0601.FullCornerLatitude;
import org.jmisb.api.klv.st0601.FullCornerLongitude;
import org.jmisb.api.klv.st0601.HorizontalFov;
import org.jmisb.api.klv.st0601.IUasDatalinkValue;
import org.jmisb.api.klv.st0601.NestedSecurityMetadata;
import org.jmisb.api.klv.st0601.NestedVmtiLocalSet;
import org.jmisb.api.klv.st0601.PlatformGroundSpeed;
import org.jmisb.api.klv.st0601.PlatformHeadingAngle;
import org.jmisb.api.klv.st0601.PlatformPitchAngleFull;
import org.jmisb.api.klv.st0601.PlatformRollAngleFull;
import org.jmisb.api.klv.st0601.PrecisionTimeStamp;
import org.jmisb.api.klv.st0601.SensorLatitude;
import org.jmisb.api.klv.st0601.SensorLongitude;
import org.jmisb.api.klv.st0601.SensorRelativeAzimuth;
import org.jmisb.api.klv.st0601.SensorRelativeElevation;
import org.jmisb.api.klv.st0601.SensorRelativeRoll;
import org.jmisb.api.klv.st0601.SensorTrueAltitude;
import org.jmisb.api.klv.st0601.SlantRange;
import org.jmisb.api.klv.st0601.UasDatalinkMessage;
import org.jmisb.api.klv.st0601.UasDatalinkString;
import org.jmisb.api.klv.st0601.UasDatalinkTag;
import org.jmisb.api.klv.st0601.VerticalFov;
import org.jmisb.api.klv.st0903.FrameHeight;
import org.jmisb.api.klv.st0903.FrameWidth;
import org.jmisb.api.klv.st0903.IVmtiMetadataValue;
import org.jmisb.api.klv.st0903.VTargetSeries;
import org.jmisb.api.klv.st0903.VmtiLocalSet;
import org.jmisb.api.klv.st0903.VmtiMetadataKey;
import org.jmisb.api.klv.st0903.vtarget.TargetCentroid;
import org.jmisb.api.klv.st0903.vtarget.VTargetMetadataKey;
import org.jmisb.api.klv.st0903.vtarget.VTargetPack;
import org.jmisb.api.video.CodecIdentifier;
import org.jmisb.api.video.KlvFormat;
import org.jmisb.api.video.MetadataFrame;
import org.jmisb.api.video.VideoFileOutput;
import org.jmisb.api.video.VideoFrame;
import org.jmisb.api.video.VideoOutputOptions;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * Generates a realistic synthetic NATO STANAG 4609 {@code .ts} stream file
 * (H.264 video + Asynchronous MISB ST 0601 UAS Datalink + ST 0102 Security + ST 0903 VMTI)
 * depicting an MQ-9A UAS orbiting a moving ground vehicle target so developers can test
 * {@code GoatCastTransmitter} and {@code GoatCastReceiver} immediately without external media.
 */
public final class Stanag4609SampleGenerator {

    private Stanag4609SampleGenerator() {}

    public static Path generateOrbitSampleTs(Path outputTs, String callsign, int durationSec, int fps)
            throws IOException {
        if (outputTs.getParent() != null) {
            Files.createDirectories(outputTs.getParent());
        }
        int width = 640;
        int height = 360;
        int rate = Math.max(5, Math.min(30, fps));
        int totalFrames = Math.max(rate * 2, durationSec * rate);
        String cs = (callsign != null && !callsign.isBlank()) ? callsign.trim() : "REAPER-11";

        // Orbit center near Grafenwoehr Training Area (49.6980 N, 11.9390 E)
        double orbitCenterLat = 49.6980;
        double orbitCenterLon = 11.9390;
        double orbitRadiusDegLat = 0.0160; // ~1.78 km
        double orbitRadiusDegLon = 0.0245;
        double altMsl = 1_350.0;
        double groundElevMsl = 415.0;

        VideoOutputOptions opts = new VideoOutputOptions(
                width, height, 1_500_000, rate, rate, KlvFormat.Asynchronous, CodecIdentifier.H264);

        long baseEpochMs = Instant.now().toEpochMilli();
        try (VideoFileOutput out = new VideoFileOutput(opts)) {
            out.open(outputTs.toAbsolutePath().toString());

            for (int f = 0; f < totalFrames; f++) {
                double tSec = f / (double) rate;
                // Complete 1 full 360-degree orbit across the clip so looping is seamless
                double theta = (2.0 * Math.PI * f) / totalFrames;

                double sensorLat = orbitCenterLat + orbitRadiusDegLat * Math.cos(theta);
                double sensorLon = orbitCenterLon + orbitRadiusDegLon * Math.sin(theta);
                // Tangent heading along clockwise/counter-clockwise orbit
                double dLat = -orbitRadiusDegLat * Math.sin(theta);
                double dLon = orbitRadiusDegLon * Math.cos(theta) * Math.cos(Math.toRadians(orbitCenterLat));
                double headingDeg = (Math.toDegrees(Math.atan2(dLon, dLat)) + 360.0) % 360.0;

                // Moving ground vehicle target slowly driving along a road near orbit center
                double tgtLat = orbitCenterLat + 0.0022 * Math.sin(theta * 2.0);
                double tgtLon = orbitCenterLon + 0.0032 * Math.cos(theta);

                // Gimbal stares near orbit center (slightly offset so target moves across frame!)
                double stareLat = orbitCenterLat + 0.0010 * Math.sin(theta);
                double stareLon = orbitCenterLon + 0.0014 * Math.cos(theta);

                // Compute slant range & gimbal look angles toward stare point
                double northM = (stareLat - sensorLat) * 111_132.92;
                double eastM = (stareLon - sensorLon) * 111_132.92 * Math.cos(Math.toRadians(sensorLat));
                double downM = altMsl - groundElevMsl;
                double horizDistM = Math.hypot(northM, eastM);
                double slantRangeM = Math.hypot(horizDistM, downM);
                double lookTrueAz = (Math.toDegrees(Math.atan2(eastM, northM)) + 360.0) % 360.0;
                double relAzDeg = (lookTrueAz - headingDeg + 360.0) % 360.0;
                double relElDeg = -Math.toDegrees(Math.atan2(downM, Math.max(1.0, horizDistM)));

                double hfovDeg = 18.0;
                double vfovDeg = 10.2;

                // Project realistic rotated 4-corner ground footprint via FmvFootprintProjector
                FmvFootprintProjector.ProjectedFootprint proj = FmvFootprintProjector.projectFromSensorPose(
                        sensorLat, sensorLon, altMsl,
                        headingDeg, 0.0, -12.0,
                        relAzDeg, relElDeg, 0.0,
                        hfovDeg, vfovDeg,
                        (lat, lon) -> groundElevMsl);

                double[] cLats = proj != null ? proj.cornerLats : new double[]{
                        stareLat + 0.0025, stareLat + 0.0025, stareLat - 0.0025, stareLat - 0.0025};
                double[] cLons = proj != null ? proj.cornerLons : new double[]{
                        stareLon - 0.0035, stareLon + 0.0035, stareLon + 0.0035, stareLon - 0.0035};

                // Target pixel position inside video frame
                int tgtCol = (int) Math.round(width * (0.50 + 0.22 * Math.cos(theta * 2.0)));
                int tgtRow = (int) Math.round(height * (0.50 + 0.20 * Math.sin(theta * 2.0)));
                tgtCol = Math.max(40, Math.min(width - 40, tgtCol));
                tgtRow = Math.max(40, Math.min(height - 40, tgtRow));

                BufferedImage img = renderSyntheticEoIrFrame(
                        width, height, f, tSec, cs, sensorLat, sensorLon, altMsl,
                        headingDeg, slantRangeM, stareLat, stareLon, tgtCol, tgtRow);
                out.addVideoFrame(new VideoFrame(img, tSec));

                SortedMap<UasDatalinkTag, IUasDatalinkValue> map = new TreeMap<>();
                long frameEpochUs = (baseEpochMs + Math.round(tSec * 1000.0)) * 1000L;
                map.put(UasDatalinkTag.PrecisionTimeStamp, new PrecisionTimeStamp(frameEpochUs));
                map.put(UasDatalinkTag.MissionId, new UasDatalinkString(UasDatalinkString.MISSION_ID, "GOAT-CAST-DEMO"));
                map.put(UasDatalinkTag.PlatformCallSign, new UasDatalinkString(UasDatalinkString.PLATFORM_CALL_SIGN, cs));
                map.put(UasDatalinkTag.PlatformTailNumber, new UasDatalinkString(UasDatalinkString.PLATFORM_TAIL_NUMBER, "AF-09-011"));
                map.put(UasDatalinkTag.PlatformDesignation, new UasDatalinkString(UasDatalinkString.PLATFORM_DESIGNATION, "MQ-9A"));
                map.put(UasDatalinkTag.ImageSourceSensor, new UasDatalinkString(UasDatalinkString.IMAGE_SOURCE_SENSOR, "MTS-B EO/IR"));
                map.put(UasDatalinkTag.PlatformHeadingAngle, new PlatformHeadingAngle(headingDeg));
                map.put(UasDatalinkTag.PlatformPitchAngleFull, new PlatformPitchAngleFull(0.8));
                map.put(UasDatalinkTag.PlatformRollAngleFull, new PlatformRollAngleFull(-12.0));
                map.put(UasDatalinkTag.PlatformGroundSpeed, new PlatformGroundSpeed((short) 58));
                map.put(UasDatalinkTag.SensorLatitude, new SensorLatitude(sensorLat));
                map.put(UasDatalinkTag.SensorLongitude, new SensorLongitude(sensorLon));
                map.put(UasDatalinkTag.SensorTrueAltitude, new SensorTrueAltitude(altMsl));
                map.put(UasDatalinkTag.SensorHorizontalFov, new HorizontalFov(hfovDeg));
                map.put(UasDatalinkTag.SensorVerticalFov, new VerticalFov(vfovDeg));
                map.put(UasDatalinkTag.SensorRelativeAzimuthAngle, new SensorRelativeAzimuth(relAzDeg));
                map.put(UasDatalinkTag.SensorRelativeElevationAngle, new SensorRelativeElevation(relElDeg));
                map.put(UasDatalinkTag.SensorRelativeRollAngle, new SensorRelativeRoll(0.0));
                map.put(UasDatalinkTag.SlantRange, new SlantRange(slantRangeM));
                map.put(UasDatalinkTag.FrameCenterLatitude, new FrameCenterLatitude(stareLat));
                map.put(UasDatalinkTag.FrameCenterLongitude, new FrameCenterLongitude(stareLon));
                map.put(UasDatalinkTag.FrameCenterElevation, new FrameCenterElevation(groundElevMsl));

                map.put(UasDatalinkTag.CornerLatPt1, new FullCornerLatitude(cLats[0], FullCornerLatitude.CORNER_LAT_1));
                map.put(UasDatalinkTag.CornerLonPt1, new FullCornerLongitude(cLons[0], FullCornerLongitude.CORNER_LON_1));
                map.put(UasDatalinkTag.CornerLatPt2, new FullCornerLatitude(cLats[1], FullCornerLatitude.CORNER_LAT_2));
                map.put(UasDatalinkTag.CornerLonPt2, new FullCornerLongitude(cLons[1], FullCornerLongitude.CORNER_LON_2));
                map.put(UasDatalinkTag.CornerLatPt3, new FullCornerLatitude(cLats[2], FullCornerLatitude.CORNER_LAT_3));
                map.put(UasDatalinkTag.CornerLonPt3, new FullCornerLongitude(cLons[2], FullCornerLongitude.CORNER_LON_3));
                map.put(UasDatalinkTag.CornerLatPt4, new FullCornerLatitude(cLats[3], FullCornerLatitude.CORNER_LAT_4));
                map.put(UasDatalinkTag.CornerLonPt4, new FullCornerLongitude(cLons[3], FullCornerLongitude.CORNER_LON_4));

                // MISB ST 0102 Security Metadata (UNCLASSIFIED//FOUO demo banner)
                SortedMap<SecurityMetadataKey, ISecurityMetadataValue> sec = new TreeMap<>();
                sec.put(SecurityMetadataKey.SecurityClassification, new ClassificationLocal(Classification.UNCLASSIFIED));
                sec.put(SecurityMetadataKey.CcCodingMethod, new CcMethod(CountryCodingMethod.ISO3166_THREE_LETTER));
                sec.put(SecurityMetadataKey.ClassifyingCountry, new SecurityMetadataString(SecurityMetadataString.CLASSIFYING_COUNTRY, "//USA"));
                sec.put(SecurityMetadataKey.Version, new ST0102Version(12));
                map.put(UasDatalinkTag.SecurityLocalMetadataSet, new NestedSecurityMetadata(new SecurityMetadataLocalSet(sec)));

                // MISB ST 0903 VMTI Moving Target tracking the animated vehicle pixel centroid
                Map<VTargetMetadataKey, IVmtiMetadataValue> tFields = new HashMap<>();
                long pixelNum = (long) tgtRow * width + tgtCol + 1L;
                tFields.put(VTargetMetadataKey.TargetCentroid, new TargetCentroid(pixelNum));
                VTargetPack pack = new VTargetPack(101, tFields);
                Map<VmtiMetadataKey, IVmtiMetadataValue> vmtiMap = new HashMap<>();
                vmtiMap.put(VmtiMetadataKey.FrameWidth, new FrameWidth(width));
                vmtiMap.put(VmtiMetadataKey.FrameHeight, new FrameHeight(height));
                vmtiMap.put(VmtiMetadataKey.VTargetSeries, new VTargetSeries(Collections.singletonList(pack)));
                map.put(UasDatalinkTag.VmtiLocalDataSet, new NestedVmtiLocalSet(new VmtiLocalSet(vmtiMap)));

                out.addMetadataFrame(new MetadataFrame(new UasDatalinkMessage(map), tSec));
            }
        }
        return outputTs;
    }

    private static BufferedImage renderSyntheticEoIrFrame(
            int w, int h, int frameIdx, double tSec, String callsign,
            double uasLat, double uasLon, double altM, double hdgDeg, double slantM,
            double ctrLat, double ctrLon, int tgtCol, int tgtRow) {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_3BYTE_BGR);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

        // Simulated FLIR dark slate-green terrain backdrop
        g.setColor(new Color(14, 24, 22));
        g.fillRect(0, 0, w, h);

        // Scrolling terrain grid & road network
        int panX = (int) Math.round(Math.cos(tSec * 0.6) * 45);
        int panY = (int) Math.round(Math.sin(tSec * 0.6) * 35);
        g.setColor(new Color(28, 48, 42));
        for (int x = -80; x < w + 80; x += 48) {
            g.drawLine(x + panX, 0, x + panX - 30, h);
        }
        for (int y = -80; y < h + 80; y += 48) {
            g.drawLine(0, y + panY, w, y + panY + 20);
        }

        // Simulated road passing under target
        g.setStroke(new BasicStroke(10f));
        g.setColor(new Color(42, 62, 56));
        g.drawLine(40, h - 40 + panY / 2, w - 40, 50 + panY / 2);

        // Hot FLIR vehicle target + VMTI track gate box
        g.setColor(new Color(245, 250, 245));
        g.fillRoundRect(tgtCol - 9, tgtRow - 5, 18, 10, 4, 4);
        g.setStroke(new BasicStroke(1.5f));
        g.setColor(new Color(251, 191, 36));
        g.drawRect(tgtCol - 18, tgtRow - 14, 36, 28);
        g.setFont(new Font("Monospaced", Font.BOLD, 11));
        g.drawString("VMTI-101", tgtCol - 24, tgtRow - 18);

        // Gimbal boresight reticle at frame center
        int cx = w / 2;
        int cy = h / 2;
        g.setColor(new Color(56, 189, 248, 210));
        g.setStroke(new BasicStroke(1.4f));
        g.drawLine(cx - 38, cy, cx - 10, cy);
        g.drawLine(cx + 10, cy, cx + 38, cy);
        g.drawLine(cx, cy - 38, cx, cy - 10);
        g.drawLine(cx, cy + 10, cx, cy + 38);
        g.drawOval(cx - 4, cy - 4, 8, 8);

        // Top & bottom STANAG 4609 OSD telemetry burn-in
        g.setColor(new Color(0, 0, 0, 150));
        g.fillRect(0, 0, w, 26);
        g.fillRect(0, h - 26, w, 26);

        g.setColor(new Color(134, 239, 172));
        g.setFont(new Font("Monospaced", Font.BOLD, 12));
        g.drawString(String.format(Locale.US, "%s  HDG %05.1f deg  ALT %.0fm MSL  RNG %.0fm",
                callsign, hdgDeg, altM, slantM), 10, 17);

        g.setColor(new Color(226, 232, 240));
        g.drawString(String.format(Locale.US, "CTR %.5f, %.5f   FRM #%04d   T+%.1fs",
                ctrLat, ctrLon, frameIdx, tSec), 10, h - 9);

        g.dispose();
        return img;
    }
}
