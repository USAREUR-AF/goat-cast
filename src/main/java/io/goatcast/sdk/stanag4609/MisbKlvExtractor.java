package io.goatcast.sdk.stanag4609;

import org.jmisb.api.common.IInvalidDataHandlerStrategy;
import org.jmisb.api.common.InvalidDataHandler;
import org.jmisb.api.common.KlvParseException;
import org.jmisb.api.common.LogOnInvalidDataStrategy;
import org.jmisb.api.klv.IKlvKey;
import org.jmisb.api.klv.IKlvValue;
import org.jmisb.api.klv.IMisbMessage;
import org.jmisb.api.klv.KlvParser;
import org.jmisb.api.klv.st0102.ISecurityMetadataValue;
import org.jmisb.api.klv.st0102.SecurityMetadataKey;
import org.jmisb.api.klv.st0102.localset.SecurityMetadataLocalSet;
import org.jmisb.api.klv.st0601.AltitudeAGL;
import org.jmisb.api.klv.st0601.CornerOffset;
import org.jmisb.api.klv.st0601.HorizontalFov;
import org.jmisb.api.klv.st0601.IUasDatalinkValue;
import org.jmisb.api.klv.st0601.NestedSecurityMetadata;
import org.jmisb.api.klv.st0601.NestedVmtiLocalSet;
import org.jmisb.api.klv.st0601.PlatformPitchAngleFull;
import org.jmisb.api.klv.st0601.PlatformRollAngleFull;
import org.jmisb.api.klv.st0601.PrecisionTimeStamp;
import org.jmisb.api.klv.st0601.SensorRelativeAzimuth;
import org.jmisb.api.klv.st0601.SensorRelativeElevation;
import org.jmisb.api.klv.st0601.SensorRelativeRoll;
import org.jmisb.api.klv.st0601.TargetWidth;
import org.jmisb.api.klv.st0601.UasDatalinkAltitude;
import org.jmisb.api.klv.st0601.UasDatalinkAngle;
import org.jmisb.api.klv.st0601.UasDatalinkAngle360;
import org.jmisb.api.klv.st0601.UasDatalinkLatitude;
import org.jmisb.api.klv.st0601.UasDatalinkLongitude;
import org.jmisb.api.klv.st0601.UasDatalinkMessage;
import org.jmisb.api.klv.st0601.UasDatalinkSpeed;
import org.jmisb.api.klv.st0601.UasDatalinkString;
import org.jmisb.api.klv.st0601.UasDatalinkTag;
import org.jmisb.api.klv.st0601.UasRange;
import org.jmisb.api.klv.st0601.VerticalFov;
import org.jmisb.api.klv.st0903.IVmtiMetadataValue;
import org.jmisb.api.klv.st0903.VTargetSeries;
import org.jmisb.api.klv.st0903.VmtiLocalSet;
import org.jmisb.api.klv.st0903.VmtiMetadataKey;
import org.jmisb.api.klv.st0903.shared.LocationPack;
import org.jmisb.api.klv.st0903.shared.VmtiV3Value;
import org.jmisb.api.klv.st0903.vtarget.AbstractPixelIndex;
import org.jmisb.api.klv.st0903.vtarget.AbstractTargetLocationOffset;
import org.jmisb.api.klv.st0903.vtarget.PixelNumber;
import org.jmisb.api.klv.st0903.vtarget.TargetLocation;
import org.jmisb.api.klv.st0903.vtarget.VTargetMetadataKey;
import org.jmisb.api.klv.st0903.vtarget.VTargetPack;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Decodes Asynchronous (0x06 KLVA), Synchronous (0x15 Metadata AU), and raw BER-TLV
 * STANAG 4609 KLV payloads into {@link FmvTelemetry} instances using jMISB
 * (MISB ST 0601, ST 0102, and ST 0903 VMTI).
 */
public final class MisbKlvExtractor {

    private static final byte UL_0 = 0x06;
    private static final byte UL_1 = 0x0E;
    private static final byte UL_2 = 0x2B;
    private static final byte UL_3 = 0x34;

    static {
        InvalidDataHandler idh = InvalidDataHandler.getInstance();
        IInvalidDataHandlerStrategy tolerant = new LogOnInvalidDataStrategy();
        idh.setInvalidFieldEncodingStrategy(tolerant);
        idh.setMissingChecksumStrategy(tolerant);
        idh.setOverrunStrategy(tolerant);
    }

    private MisbKlvExtractor() {}

    public static List<FmvTelemetry> parsePesPayload(
            byte[] pesPayload,
            String streamIdHint,
            int programNumber,
            long pts90k,
            boolean enableRayCastFallback,
            TerrainElevationProvider terrainProvider) {
        if (pesPayload == null || pesPayload.length < 18) {
            return List.of();
        }
        record ParsedPacket(IMisbMessage msg, byte[] rawBytes) {}
        List<ParsedPacket> messages = new ArrayList<>();
        int cursor = 0;
        while (cursor <= pesPayload.length - 18) {
            int ulIdx = findSmpteUlOffset(pesPayload, cursor);
            if (ulIdx < 0 || ulIdx + 17 > pesPayload.length) {
                break;
            }
            int totalKlvLen = readBerPacketLength(pesPayload, ulIdx);
            if (totalKlvLen <= 0 || ulIdx + totalKlvLen > pesPayload.length) {
                break;
            }
            byte[] exactKlv = Arrays.copyOfRange(pesPayload, ulIdx, ulIdx + totalKlvLen);
            try {
                List<IMisbMessage> parsed = KlvParser.parseBytes(exactKlv);
                if (parsed != null) {
                    for (IMisbMessage m : parsed) {
                        messages.add(new ParsedPacket(m, exactKlv));
                    }
                }
            } catch (KlvParseException | RuntimeException ignored) {
            }
            cursor = ulIdx + totalKlvLen;
        }
        if (messages.isEmpty()) {
            return List.of();
        }

        List<FmvTelemetry> out = new ArrayList<>(messages.size());
        VmtiLocalSet standaloneVmti = null;
        for (ParsedPacket pp : messages) {
            if (pp.msg() instanceof VmtiLocalSet vls) {
                standaloneVmti = vls;
            }
        }
        for (ParsedPacket pp : messages) {
            if (pp.msg() instanceof UasDatalinkMessage uas) {
                FmvTelemetry snap = extractUasDatalink(
                        uas, standaloneVmti, streamIdHint,
                        programNumber, pts90k, enableRayCastFallback, terrainProvider, pp.rawBytes());
                if (snap != null) {
                    out.add(snap);
                }
            }
        }
        return out;
    }

    public static int findSmpteUlOffset(byte[] buf, int fromIdx) {
        if (buf == null) return -1;
        int limit = buf.length - 16;
        for (int i = Math.max(0, fromIdx); i <= limit; i++) {
            if (buf[i] == UL_0 && buf[i + 1] == UL_1 && buf[i + 2] == UL_2 && buf[i + 3] == UL_3) {
                return i;
            }
        }
        return -1;
    }

    private static int readBerPacketLength(byte[] buf, int ulIdx) {
        if (ulIdx + 17 > buf.length) return -1;
        int b0 = buf[ulIdx + 16] & 0xFF;
        if ((b0 & 0x80) == 0) {
            return 16 + 1 + b0;
        }
        int numBytes = b0 & 0x7F;
        if (numBytes <= 0 || numBytes > 4 || ulIdx + 17 + numBytes > buf.length) {
            return -1;
        }
        int valLen = 0;
        for (int i = 0; i < numBytes; i++) {
            valLen = (valLen << 8) | (buf[ulIdx + 17 + i] & 0xFF);
        }
        return valLen >= 0 ? (16 + 1 + numBytes + valLen) : -1;
    }

    private static FmvTelemetry extractUasDatalink(
            UasDatalinkMessage msg,
            VmtiLocalSet standaloneVmti,
            String streamIdHint,
            int programNumber,
            long pts90k,
            boolean enableRayCastFallback,
            TerrainElevationProvider terrainProvider,
            byte[] rawKlvBytes) {
        Map<String, String> displayTags = new LinkedHashMap<>();
        for (UasDatalinkTag tag : msg.getIdentifiers()) {
            IUasDatalinkValue v = msg.getField(tag);
            if (v != null) {
                displayTags.put(tag.name() + " (Tag " + tag.getCode() + ")", v.getDisplayableValue());
            }
        }

        long utcEpochMs = System.currentTimeMillis();
        long precisionTimestampUs = utcEpochMs * 1000L;
        IUasDatalinkValue ptsVal = msg.getField(UasDatalinkTag.PrecisionTimeStamp);
        if (ptsVal instanceof PrecisionTimeStamp pts && pts.getMicroseconds() > 0L) {
            precisionTimestampUs = pts.getMicroseconds();
            utcEpochMs = precisionTimestampUs / 1000L;
        }

        String missionId = readString(msg, UasDatalinkTag.MissionId);
        String tailNumber = readString(msg, UasDatalinkTag.PlatformTailNumber);
        String designation = readString(msg, UasDatalinkTag.PlatformDesignation);
        String callsign = readString(msg, UasDatalinkTag.PlatformCallSign);
        String sensorName = readString(msg, UasDatalinkTag.ImageSourceSensor);

        String classification = null;
        String countryCoding = null;
        String caveats = null;
        IUasDatalinkValue secVal = msg.getField(UasDatalinkTag.SecurityLocalMetadataSet);
        if (secVal instanceof NestedSecurityMetadata nsm && nsm.getLocalSet() != null) {
            SecurityMetadataLocalSet sls = nsm.getLocalSet();
            classification = readSecurityField(sls, SecurityMetadataKey.SecurityClassification);
            countryCoding = readSecurityField(sls, SecurityMetadataKey.ClassifyingCountry);
            caveats = readSecurityField(sls, SecurityMetadataKey.Caveats);
        }

        double sensorLat = readLat(msg, UasDatalinkTag.SensorLatitude);
        double sensorLon = readLon(msg, UasDatalinkTag.SensorLongitude);
        double altMslM = readAlt(msg, UasDatalinkTag.SensorTrueAltitude);
        double altHaeM = readAlt(msg, UasDatalinkTag.SensorEllipsoidHeight);
        double altAglM = Double.NaN;
        IUasDatalinkValue aglVal = msg.getField(UasDatalinkTag.AltitudeAgl);
        if (aglVal instanceof AltitudeAGL agl) {
            altAglM = agl.getMeters();
        }

        double headingDeg = readAngle360(msg, UasDatalinkTag.PlatformHeadingAngle);
        double pitchDeg = readPitch(msg);
        double rollDeg = readRoll(msg);
        double groundSpeedMps = readSpeed(msg, UasDatalinkTag.PlatformGroundSpeed);
        double trueAirspeedMps = readSpeed(msg, UasDatalinkTag.PlatformTrueAirspeed);
        if (!Double.isFinite(groundSpeedMps) && Double.isFinite(trueAirspeedMps)) {
            groundSpeedMps = trueAirspeedMps;
        }

        double hfovDeg = Double.NaN;
        IUasDatalinkValue hfVal = msg.getField(UasDatalinkTag.SensorHorizontalFov);
        if (hfVal instanceof HorizontalFov hf) hfovDeg = hf.getDegrees();

        double vfovDeg = Double.NaN;
        IUasDatalinkValue vfVal = msg.getField(UasDatalinkTag.SensorVerticalFov);
        if (vfVal instanceof VerticalFov vf) vfovDeg = vf.getDegrees();

        double relAzDeg = Double.NaN;
        IUasDatalinkValue razVal = msg.getField(UasDatalinkTag.SensorRelativeAzimuthAngle);
        if (razVal instanceof SensorRelativeAzimuth raz) relAzDeg = raz.getDegrees();

        double relElDeg = Double.NaN;
        IUasDatalinkValue relVal = msg.getField(UasDatalinkTag.SensorRelativeElevationAngle);
        if (relVal instanceof SensorRelativeElevation rel) relElDeg = rel.getDegrees();

        double relRollDeg = Double.NaN;
        IUasDatalinkValue rrlVal = msg.getField(UasDatalinkTag.SensorRelativeRollAngle);
        if (rrlVal instanceof SensorRelativeRoll rrl) relRollDeg = rrl.getDegrees();

        double slantRangeM = readRange(msg, UasDatalinkTag.SlantRange);
        double targetWidthM = Double.NaN;
        IUasDatalinkValue twVal = msg.getField(UasDatalinkTag.TargetWidth);
        if (twVal instanceof TargetWidth tw) targetWidthM = tw.getMeters();

        double centerLat = readLat(msg, UasDatalinkTag.FrameCenterLatitude);
        double centerLon = readLon(msg, UasDatalinkTag.FrameCenterLongitude);
        double centerElevMslM = readAlt(msg, UasDatalinkTag.FrameCenterElevation);

        double[] cornerLats = null;
        double[] cornerLons = null;
        boolean rayCastUsed = false;

        double cLat1 = readLat(msg, UasDatalinkTag.CornerLatPt1);
        double cLon1 = readLon(msg, UasDatalinkTag.CornerLonPt1);
        double cLat2 = readLat(msg, UasDatalinkTag.CornerLatPt2);
        double cLon2 = readLon(msg, UasDatalinkTag.CornerLonPt2);
        double cLat3 = readLat(msg, UasDatalinkTag.CornerLatPt3);
        double cLon3 = readLon(msg, UasDatalinkTag.CornerLonPt3);
        double cLat4 = readLat(msg, UasDatalinkTag.CornerLatPt4);
        double cLon4 = readLon(msg, UasDatalinkTag.CornerLonPt4);

        if (Double.isFinite(cLat1) && Double.isFinite(cLon1)
                && Double.isFinite(cLat2) && Double.isFinite(cLon2)
                && Double.isFinite(cLat3) && Double.isFinite(cLon3)
                && Double.isFinite(cLat4) && Double.isFinite(cLon4)) {
            cornerLats = new double[]{cLat1, cLat2, cLat3, cLat4};
            cornerLons = new double[]{cLon1, cLon2, cLon3, cLon4};
        } else if (Double.isFinite(centerLat) && Double.isFinite(centerLon)) {
            double oLat1 = readCornerOffset(msg, UasDatalinkTag.OffsetCornerLatitudePoint1);
            double oLon1 = readCornerOffset(msg, UasDatalinkTag.OffsetCornerLongitudePoint1);
            double oLat2 = readCornerOffset(msg, UasDatalinkTag.OffsetCornerLatitudePoint2);
            double oLon2 = readCornerOffset(msg, UasDatalinkTag.OffsetCornerLongitudePoint2);
            double oLat3 = readCornerOffset(msg, UasDatalinkTag.OffsetCornerLatitudePoint3);
            double oLon3 = readCornerOffset(msg, UasDatalinkTag.OffsetCornerLongitudePoint3);
            double oLat4 = readCornerOffset(msg, UasDatalinkTag.OffsetCornerLatitudePoint4);
            double oLon4 = readCornerOffset(msg, UasDatalinkTag.OffsetCornerLongitudePoint4);
            if (Double.isFinite(oLat1) && Double.isFinite(oLon1)
                    && Double.isFinite(oLat2) && Double.isFinite(oLon2)
                    && Double.isFinite(oLat3) && Double.isFinite(oLon3)
                    && Double.isFinite(oLat4) && Double.isFinite(oLon4)) {
                cornerLats = new double[]{
                        centerLat + oLat1, centerLat + oLat2, centerLat + oLat3, centerLat + oLat4};
                cornerLons = new double[]{
                        centerLon + oLon1, centerLon + oLon2, centerLon + oLon3, centerLon + oLon4};
            }
        }

        if (cornerLats == null && enableRayCastFallback
                && Double.isFinite(sensorLat) && Double.isFinite(sensorLon)) {
            double effAlt = Double.isFinite(altMslM) ? altMslM : (Double.isFinite(altHaeM) ? altHaeM : 500.0);
            FmvFootprintProjector.ProjectedFootprint proj = FmvFootprintProjector.projectFromSensorPose(
                    sensorLat, sensorLon, effAlt,
                    headingDeg, pitchDeg, rollDeg,
                    relAzDeg, relElDeg, relRollDeg,
                    hfovDeg, vfovDeg, terrainProvider);
            if (proj != null) {
                cornerLats = proj.cornerLats;
                cornerLons = proj.cornerLons;
                rayCastUsed = true;
                if (!Double.isFinite(centerLat) || !Double.isFinite(centerLon)) {
                    centerLat = proj.centerLat;
                    centerLon = proj.centerLon;
                    centerElevMslM = proj.centerElevMslM;
                }
                if (!Double.isFinite(slantRangeM)) {
                    slantRangeM = proj.slantRangeM;
                }
            }
        }

        if ((!Double.isFinite(centerLat) || !Double.isFinite(centerLon)) && cornerLats != null) {
            centerLat = 0.25 * (cornerLats[0] + cornerLats[1] + cornerLats[2] + cornerLats[3]);
            centerLon = 0.25 * (cornerLons[0] + cornerLons[1] + cornerLons[2] + cornerLons[3]);
        }

        VmtiLocalSet vmtiSet = standaloneVmti;
        IUasDatalinkValue nestedVmti = msg.getField(UasDatalinkTag.VmtiLocalDataSet);
        if (nestedVmti instanceof NestedVmtiLocalSet nv && nv.getVmti() != null) {
            vmtiSet = nv.getVmti();
        }
        List<FmvTelemetry.VmtiTarget> vmtiTargets = extractVmtiTargets(
                vmtiSet, centerLat, centerLon, centerElevMslM, cornerLats, cornerLons);

        String resolvedStreamId = resolveStableStreamId(streamIdHint, programNumber, callsign, tailNumber, missionId);

        return new FmvTelemetry(
                resolvedStreamId,
                programNumber,
                utcEpochMs,
                precisionTimestampUs,
                pts90k,
                missionId,
                tailNumber,
                designation,
                callsign,
                sensorName,
                classification,
                countryCoding,
                caveats,
                sensorLat,
                sensorLon,
                altMslM,
                altHaeM,
                altAglM,
                headingDeg,
                pitchDeg,
                rollDeg,
                groundSpeedMps,
                trueAirspeedMps,
                hfovDeg,
                vfovDeg,
                relAzDeg,
                relElDeg,
                relRollDeg,
                slantRangeM,
                targetWidthM,
                centerLat,
                centerLon,
                centerElevMslM,
                cornerLats,
                cornerLons,
                rayCastUsed,
                vmtiTargets,
                displayTags,
                rawKlvBytes);
    }

    private static List<FmvTelemetry.VmtiTarget> extractVmtiTargets(
            VmtiLocalSet vmti,
            double centerLat,
            double centerLon,
            double centerElevMslM,
            double[] cornerLats,
            double[] cornerLons) {
        if (vmti == null) return List.of();
        IVmtiMetadataValue seriesVal = vmti.getField(VmtiMetadataKey.VTargetSeries);
        if (!(seriesVal instanceof VTargetSeries series) || series.getVTargets() == null) {
            return List.of();
        }
        int frameW = 1920;
        int frameH = 1080;
        if (vmti.getField(VmtiMetadataKey.FrameWidth) instanceof VmtiV3Value fw && fw.getValue() > 0) {
            frameW = fw.getValue();
        }
        if (vmti.getField(VmtiMetadataKey.FrameHeight) instanceof VmtiV3Value fh && fh.getValue() > 0) {
            frameH = fh.getValue();
        }

        List<FmvTelemetry.VmtiTarget> results = new ArrayList<>();
        for (VTargetPack pack : series.getVTargets()) {
            if (pack == null) continue;
            int tid = pack.getTargetIdentifier();
            double tLat = Double.NaN;
            double tLon = Double.NaN;
            double tHae = Double.isFinite(centerElevMslM) ? centerElevMslM : 0.0;
            int pixCol = -1;
            int pixRow = -1;
            int conf = 80;
            int prio = 1;

            if (pack.getField(VTargetMetadataKey.CentroidPixColumn) instanceof AbstractPixelIndex pc) {
                pixCol = (int) pc.getValue();
            }
            if (pack.getField(VTargetMetadataKey.CentroidPixRow) instanceof AbstractPixelIndex pr) {
                pixRow = (int) pr.getValue();
            }
            if ((pixCol < 0 || pixRow < 0)
                    && pack.getField(VTargetMetadataKey.TargetCentroid) instanceof PixelNumber pn
                    && frameW > 0) {
                long num = Math.max(0L, pn.getPixelNumber() - 1L);
                pixRow = (int) (num / frameW);
                pixCol = (int) (num % frameW);
            }

            if (pack.getField(VTargetMetadataKey.TargetLocation) instanceof TargetLocation tl
                    && tl.getTargetLocation() != null) {
                LocationPack lp = tl.getTargetLocation();
                if (lp.getLat() != null && lp.getLon() != null) {
                    tLat = lp.getLat();
                    tLon = lp.getLon();
                    if (lp.getHae() != null && Double.isFinite(lp.getHae())) {
                        tHae = lp.getHae();
                    }
                }
            }
            if (!Double.isFinite(tLat) && Double.isFinite(centerLat) && Double.isFinite(centerLon)) {
                IVmtiMetadataValue dLatV = pack.getField(VTargetMetadataKey.TargetLocationOffsetLat);
                IVmtiMetadataValue dLonV = pack.getField(VTargetMetadataKey.TargetLocationOffsetLon);
                if (dLatV instanceof AbstractTargetLocationOffset dLa
                        && dLonV instanceof AbstractTargetLocationOffset dLo) {
                    tLat = centerLat + dLa.getValue();
                    tLon = centerLon + dLo.getValue();
                }
            }
            if (!Double.isFinite(tLat) && pixCol >= 0 && pixRow >= 0 && cornerLats != null && frameW > 0 && frameH > 0) {
                double u = (double) pixCol / (double) frameW;
                double v = (double) pixRow / (double) frameH;
                double[] ll = FmvFootprintProjector.projectNormalizedImageUvToLatLon(u, v, cornerLats, cornerLons);
                if (ll != null) {
                    tLat = ll[0];
                    tLon = ll[1];
                }
            }

            if (Double.isFinite(tLat) && Double.isFinite(tLon)
                    && Math.abs(tLat) <= 90.0 && Math.abs(tLon) <= 180.0) {
                results.add(new FmvTelemetry.VmtiTarget(
                        tid, tLat, tLon, tHae, pixCol, pixRow, conf, prio));
            }
        }
        return results;
    }

    private static String resolveStableStreamId(
            String streamIdHint, int programNumber,
            String callsign, String tailNumber, String missionId) {
        if (callsign != null && !callsign.isBlank()) return callsign.trim();
        if (tailNumber != null && !tailNumber.isBlank()) return tailNumber.trim();
        if (missionId != null && !missionId.isBlank()) return missionId.trim();
        if (streamIdHint != null && !streamIdHint.isBlank()) return streamIdHint.trim();
        return programNumber > 1 ? ("UAS-P" + programNumber) : "UAS";
    }

    private static String readString(UasDatalinkMessage msg, UasDatalinkTag tag) {
        IUasDatalinkValue v = msg.getField(tag);
        if (v instanceof UasDatalinkString s) {
            String raw = s.getValue();
            return (raw != null && !raw.isBlank()) ? raw.trim() : null;
        }
        return v != null ? v.getDisplayableValue() : null;
    }

    private static String readSecurityField(SecurityMetadataLocalSet sls, IKlvKey key) {
        IKlvValue v = sls.getField(key);
        if (v instanceof ISecurityMetadataValue sv) {
            String raw = sv.getDisplayableValue();
            return (raw != null && !raw.isBlank()) ? raw.trim() : null;
        }
        return null;
    }

    private static double readLat(UasDatalinkMessage msg, UasDatalinkTag tag) {
        IUasDatalinkValue v = msg.getField(tag);
        return (v instanceof UasDatalinkLatitude lat) ? lat.getDegrees() : Double.NaN;
    }

    private static double readLon(UasDatalinkMessage msg, UasDatalinkTag tag) {
        IUasDatalinkValue v = msg.getField(tag);
        return (v instanceof UasDatalinkLongitude lon) ? lon.getDegrees() : Double.NaN;
    }

    private static double readAlt(UasDatalinkMessage msg, UasDatalinkTag tag) {
        IUasDatalinkValue v = msg.getField(tag);
        return (v instanceof UasDatalinkAltitude alt) ? alt.getMeters() : Double.NaN;
    }

    private static double readAngle360(UasDatalinkMessage msg, UasDatalinkTag tag) {
        IUasDatalinkValue v = msg.getField(tag);
        return (v instanceof UasDatalinkAngle360 a) ? a.getDegrees() : Double.NaN;
    }

    private static double readPitch(UasDatalinkMessage msg) {
        IUasDatalinkValue full = msg.getField(UasDatalinkTag.PlatformPitchAngleFull);
        if (full instanceof PlatformPitchAngleFull pf && Double.isFinite(pf.getDegrees())) {
            return pf.getDegrees();
        }
        IUasDatalinkValue std = msg.getField(UasDatalinkTag.PlatformPitchAngle);
        return (std instanceof UasDatalinkAngle a) ? a.getDegrees() : Double.NaN;
    }

    private static double readRoll(UasDatalinkMessage msg) {
        IUasDatalinkValue full = msg.getField(UasDatalinkTag.PlatformRollAngleFull);
        if (full instanceof PlatformRollAngleFull rf && Double.isFinite(rf.getDegrees())) {
            return rf.getDegrees();
        }
        IUasDatalinkValue std = msg.getField(UasDatalinkTag.PlatformRollAngle);
        return (std instanceof UasDatalinkAngle a) ? a.getDegrees() : Double.NaN;
    }

    private static double readSpeed(UasDatalinkMessage msg, UasDatalinkTag tag) {
        IUasDatalinkValue v = msg.getField(tag);
        return (v instanceof UasDatalinkSpeed spd) ? (double) spd.getMetersPerSecond() : Double.NaN;
    }

    private static double readRange(UasDatalinkMessage msg, UasDatalinkTag tag) {
        IUasDatalinkValue v = msg.getField(tag);
        return (v instanceof UasRange r) ? r.getMeters() : Double.NaN;
    }

    private static double readCornerOffset(UasDatalinkMessage msg, UasDatalinkTag tag) {
        IUasDatalinkValue v = msg.getField(tag);
        return (v instanceof CornerOffset co && Double.isFinite(co.getDegrees())) ? co.getDegrees() : Double.NaN;
    }
}
