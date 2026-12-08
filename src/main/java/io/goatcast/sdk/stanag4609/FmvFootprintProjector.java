package io.goatcast.sdk.stanag4609;

/**
 * 3D pinhole camera ground ray-caster and 4-corner projective homography mapper for STANAG 4609 streams.
 *
 * <p>Used when an upstream encoder omits MISB ST 0601 Corner Tags (26-33 / 82-89) or Frame Center Tags (23-25),
 * and for projecting MISB ST 0903 VMTI pixel centroids {@code (col, row)} onto WGS-84 ground coordinates.</p>
 */
public final class FmvFootprintProjector {

    private static final double METERS_PER_DEG_LAT = 111_132.92;
    private static final double MAX_RAY_RANGE_M = 45_000.0;

    public static final class ProjectedFootprint {
        public final double centerLat;
        public final double centerLon;
        public final double centerElevMslM;
        public final double slantRangeM;
        public final double[] cornerLats;
        public final double[] cornerLons;

        public ProjectedFootprint(
                double centerLat, double centerLon, double centerElevMslM,
                double slantRangeM, double[] cornerLats, double[] cornerLons) {
            this.centerLat = centerLat;
            this.centerLon = centerLon;
            this.centerElevMslM = centerElevMslM;
            this.slantRangeM = slantRangeM;
            this.cornerLats = cornerLats;
            this.cornerLons = cornerLons;
        }
    }

    private FmvFootprintProjector() {}

    public static ProjectedFootprint projectFromSensorPose(
            double sensorLat,
            double sensorLon,
            double sensorAltMslM,
            double headingDeg,
            double pitchDeg,
            double rollDeg,
            double relAzDeg,
            double relElDeg,
            double relRollDeg,
            double hfovDeg,
            double vfovDeg,
            TerrainElevationProvider terrainProvider) {
        if (!Double.isFinite(sensorLat) || !Double.isFinite(sensorLon)) {
            return null;
        }
        double altMsl = Double.isFinite(sensorAltMslM) ? sensorAltMslM : 500.0;
        double hdg = Double.isFinite(headingDeg) ? headingDeg : 0.0;
        double pitch = Double.isFinite(pitchDeg) ? pitchDeg : 0.0;
        double roll = Double.isFinite(rollDeg) ? rollDeg : 0.0;
        double rAz = Double.isFinite(relAzDeg) ? relAzDeg : 0.0;
        double rEl = Double.isFinite(relElDeg) ? relElDeg : -30.0;
        double rRl = Double.isFinite(relRollDeg) ? relRollDeg : 0.0;
        double hfov = (Double.isFinite(hfovDeg) && hfovDeg > 0.05 && hfovDeg < 175.0) ? hfovDeg : 20.0;
        double vfov = (Double.isFinite(vfovDeg) && vfovDeg > 0.05 && vfovDeg < 175.0) ? vfovDeg : (hfov * 9.0 / 16.0);

        double baseGroundMsl = sampleTerrainMsl(terrainProvider, sensorLat, sensorLon, 0.0);
        if (altMsl <= baseGroundMsl + 2.0) {
            altMsl = baseGroundMsl + 120.0;
        }

        double[][] rNedBody = eulerYawPitchRollToNed(hdg, pitch, roll);
        double[][] rBodyCam = eulerYawPitchRollToNed(rAz, rEl, rRl);
        double[][] rNedCam = matMul3(rNedBody, rBodyCam);

        double[] boreNed = matVec3(rNedCam, new double[]{1.0, 0.0, 0.0});
        double[] centerHit = castNedRayToTerrain(
                sensorLat, sensorLon, altMsl, boreNed, baseGroundMsl, terrainProvider);
        if (centerHit == null) {
            return null;
        }

        double tanH = Math.tan(Math.toRadians(hfov * 0.5));
        double tanV = Math.tan(Math.toRadians(vfov * 0.5));
        double[][] camCorners = new double[][]{
                normalize3(new double[]{1.0, -tanH, -tanV}),
                normalize3(new double[]{1.0,  tanH, -tanV}),
                normalize3(new double[]{1.0,  tanH,  tanV}),
                normalize3(new double[]{1.0, -tanH,  tanV})
        };

        double[] cLats = new double[4];
        double[] cLons = new double[4];
        for (int i = 0; i < 4; i++) {
            double[] rayNed = matVec3(rNedCam, camCorners[i]);
            if (rayNed[2] < 0.02) {
                rayNed = normalize3(new double[]{rayNed[0], rayNed[1], 0.02});
            }
            double[] hit = castNedRayToTerrain(
                    sensorLat, sensorLon, altMsl, rayNed, centerHit[2], terrainProvider);
            if (hit == null) {
                return null;
            }
            cLats[i] = hit[0];
            cLons[i] = hit[1];
        }

        return new ProjectedFootprint(
                centerHit[0], centerHit[1], centerHit[2], centerHit[3], cLats, cLons);
    }

    public static double[] projectNormalizedImageUvToLatLon(
            double u, double v, double[] cornerLats, double[] cornerLons) {
        if (cornerLats == null || cornerLons == null || cornerLats.length != 4 || cornerLons.length != 4) {
            return null;
        }
        double uc = Math.max(0.0, Math.min(1.0, u));
        double vc = Math.max(0.0, Math.min(1.0, v));
        double w0 = (1.0 - uc) * (1.0 - vc);
        double w1 = uc * (1.0 - vc);
        double w2 = uc * vc;
        double w3 = (1.0 - uc) * vc;
        double lat = w0 * cornerLats[0] + w1 * cornerLats[1] + w2 * cornerLats[2] + w3 * cornerLats[3];
        double refLon = cornerLons[0];
        double lon = refLon
                + w1 * wrapLonDelta(cornerLons[1] - refLon)
                + w2 * wrapLonDelta(cornerLons[2] - refLon)
                + w3 * wrapLonDelta(cornerLons[3] - refLon);
        return new double[]{lat, wrapLon180(lon)};
    }

    private static double[] castNedRayToTerrain(
            double lat0, double lon0, double altMsl0,
            double[] dirNed, double fallbackGroundMsl,
            TerrainElevationProvider terrainProvider) {
        double dn = dirNed[0];
        double de = dirNed[1];
        double dd = dirNed[2];
        if (dd <= 0.005) {
            return null;
        }
        double metersPerDegLon = Math.max(1_000.0, METERS_PER_DEG_LAT * Math.cos(Math.toRadians(lat0)));
        double agl = Math.max(5.0, altMsl0 - fallbackGroundMsl);
        double slant = Math.min(MAX_RAY_RANGE_M, agl / dd);

        if (terrainProvider != null && terrainProvider != TerrainElevationProvider.SEA_LEVEL && slant < MAX_RAY_RANGE_M) {
            for (int iter = 0; iter < 2; iter++) {
                double estLat = lat0 + (dn * slant) / METERS_PER_DEG_LAT;
                double estLon = lon0 + (de * slant) / metersPerDegLon;
                double terrMsl = sampleTerrainMsl(terrainProvider, estLat, estLon, fallbackGroundMsl);
                double nextSlant = (altMsl0 - terrMsl) / dd;
                if (nextSlant > 1.0 && nextSlant <= MAX_RAY_RANGE_M) {
                    slant = nextSlant;
                }
            }
        }

        double hitLat = Math.max(-89.9999, Math.min(89.9999, lat0 + (dn * slant) / METERS_PER_DEG_LAT));
        double hitLon = wrapLon180(lon0 + (de * slant) / metersPerDegLon);
        double hitElev = sampleTerrainMsl(terrainProvider, hitLat, hitLon, fallbackGroundMsl);
        return new double[]{hitLat, hitLon, hitElev, slant};
    }

    private static double sampleTerrainMsl(
            TerrainElevationProvider svc, double lat, double lon, double fallback) {
        if (svc == null) return fallback;
        try {
            double elev = svc.elevationMetersMsl(lat, lon);
            return Double.isFinite(elev) ? elev : fallback;
        } catch (Exception e) {
            return fallback;
        }
    }

    private static double[][] eulerYawPitchRollToNed(double yawDeg, double pitchDeg, double rollDeg) {
        double cy = Math.cos(Math.toRadians(yawDeg));
        double sy = Math.sin(Math.toRadians(yawDeg));
        double cp = Math.cos(Math.toRadians(pitchDeg));
        double sp = Math.sin(Math.toRadians(pitchDeg));
        double cr = Math.cos(Math.toRadians(rollDeg));
        double sr = Math.sin(Math.toRadians(rollDeg));

        return new double[][]{
                {cy * cp, cy * sp * sr - sy * cr, cy * sp * cr + sy * sr},
                {sy * cp, sy * sp * sr + cy * cr, sy * sp * cr - cy * sr},
                {-sp,     cp * sr,                cp * cr}
        };
    }

    private static double[][] matMul3(double[][] a, double[][] b) {
        double[][] out = new double[3][3];
        for (int r = 0; r < 3; r++) {
            for (int c = 0; c < 3; r_unused(r)) {
                out[r][c] = a[r][0] * b[0][c] + a[r][1] * b[1][c] + a[r][2] * b[2][c];
                c++;
            }
        }
        return out;
    }

    private static void r_unused(int ignored) {}

    private static double[] matVec3(double[][] m, double[] v) {
        return new double[]{
                m[0][0] * v[0] + m[0][1] * v[1] + m[0][2] * v[2],
                m[1][0] * v[0] + m[1][1] * v[1] + m[1][2] * v[2],
                m[2][0] * v[0] + m[2][1] * v[1] + m[2][2] * v[2]
        };
    }

    private static double[] normalize3(double[] v) {
        double n = Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
        if (n < 1e-12) return new double[]{1.0, 0.0, 0.0};
        return new double[]{v[0] / n, v[1] / n, v[2] / n};
    }

    private static double wrapLonDelta(double d) {
        while (d > 180.0) d -= 360.0;
        while (d < -180.0) d += 360.0;
        return d;
    }

    private static double wrapLon180(double lon) {
        double x = ((lon + 180.0) % 360.0 + 360.0) % 360.0 - 180.0;
        return x == -180.0 ? 180.0 : x;
    }
}
