package io.goatcast.demo;

import org.json.JSONArray;
import org.json.JSONObject;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Asynchronous OGC WMS 1.1.1 ({@code SRS=EPSG:4326}) quadtree tile cache and offline GeoJSON
 * ({@code data/maps/world.geo.json}, {@code europe.geo.json}, {@code countries.geojson}) loader
 * for {@link GoatCastReceiverDemo}.
 */
public final class TacticalMapLayerEngine implements AutoCloseable {

    public static final int TILE_PX = 256;
    private static final int MAX_CACHED_TILES = 340;
    private static final long FAILED_RETRY_MS = 15_000L;

    public enum MapBaseSource {
        WMS_OSM("WMS: OpenStreetMap", "https://ows.terrestris.de/osm/service", "OSM-WMS", "image/png"),
        WMS_OSM_GRAY("WMS: OSM Tactical Gray", "https://ows.terrestris.de/osm-gray/service", "OSM-WMS", "image/png"),
        WMS_TOPO("WMS: Topographic", "https://ows.terrestris.de/osm/service", "TOPO-WMS", "image/png"),
        WMS_SENTINEL2("WMS: Sentinel-2 Satellite", "https://tiles.maps.eox.at/wms", "s2cloudless-2020", "image/jpeg"),
        WMS_EOX_OSM("WMS: EOX Street Map", "https://tiles.maps.eox.at/wms", "osm", "image/jpeg"),
        OFFLINE_GEOJSON("Offline: GeoJSON Maps", null, null, null),
        WMS_CUSTOM("WMS: Custom Endpoint...", null, null, "image/png");

        public final String label;
        public final String presetUrl;
        public final String presetLayers;
        public final String format;

        MapBaseSource(String label, String presetUrl, String presetLayers, String format) {
            this.label = label;
            this.presetUrl = presetUrl;
            this.presetLayers = presetLayers;
            this.format = format;
        }

        public boolean isWms() {
            return this != OFFLINE_GEOJSON;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    public static final class TileKey {
        public final String layerId;
        public final int z;
        public final int x;
        public final int y;

        public TileKey(String layerId, int z, int x, int y) {
            this.layerId = layerId;
            this.z = z;
            this.x = x;
            this.y = y;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof TileKey that)) return false;
            return z == that.z && x == that.x && y == that.y && Objects.equals(layerId, that.layerId);
        }

        @Override
        public int hashCode() {
            return Objects.hash(layerId, z, x, y);
        }
    }

    public static final class TileSample {
        public final BufferedImage image;
        public final int sx0, sy0, sx1, sy1;

        public TileSample(BufferedImage image, int sx0, int sy0, int sx1, int sy1) {
            this.image = image;
            this.sx0 = sx0;
            this.sy0 = sy0;
            this.sx1 = sx1;
            this.sy1 = sy1;
        }
    }

    public static final class GeoFeature {
        public final String name;
        public final float minLat, maxLat, minLon, maxLon;
        public final float labelLat, labelLon;
        public final float approxSpanDeg;
        /** Each element is packed {@code [lon0, lat0, lon1, lat1, ...]} coordinates for a ring. */
        public final List<float[]> rings;

        GeoFeature(String name, float minLat, float maxLat, float minLon, float maxLon,
                   float labelLat, float labelLon, float approxSpanDeg, List<float[]> rings) {
            this.name = name;
            this.minLat = minLat;
            this.maxLat = maxLat;
            this.minLon = minLon;
            this.maxLon = maxLon;
            this.labelLat = labelLat;
            this.labelLon = labelLon;
            this.approxSpanDeg = approxSpanDeg;
            this.rings = rings;
        }
    }

    private final Runnable onChangeRepaint;
    private final HttpClient httpClient;
    private final ThreadPoolExecutor tileExecutor;
    private final Map<TileKey, BufferedImage> tileCache;
    private final Set<TileKey> inFlight = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<TileKey, Long> failedUntilMs = new ConcurrentHashMap<>();

    private volatile List<GeoFeature> coarseWorld = List.of();
    private volatile List<GeoFeature> detailedGeo = List.of();
    private volatile String geoSummary = "Loading offline GeoJSON...";
    private volatile String lastWmsError = null;

    public TacticalMapLayerEngine(Runnable onChangeRepaint) {
        this.onChangeRepaint = onChangeRepaint != null ? onChangeRepaint : () -> {};
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();

        this.tileCache = Collections.synchronizedMap(new LinkedHashMap<>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<TileKey, BufferedImage> eldest) {
                return size() > MAX_CACHED_TILES;
            }
        });

        // Bounded LIFO/FIFO worker pool so freshly panned tiles execute promptly
        this.tileExecutor = new ThreadPoolExecutor(
                4, 4, 30L, TimeUnit.SECONDS,
                new LinkedBlockingDeque<>(180),
                r -> {
                    Thread t = new Thread(r, "goat-cast-wms-tile-worker");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.DiscardOldestPolicy());

        Thread geoLoader = new Thread(this::loadOfflineGeoJsonDatasets, "goat-cast-geojson-loader");
        geoLoader.setDaemon(true);
        geoLoader.start();
    }

    public static int numTilesY(int z) {
        return 1 << Math.max(0, Math.min(18, z));
    }

    public static int numTilesX(int z) {
        return 2 << Math.max(0, Math.min(18, z));
    }

    public static double tileDegSpan(int z) {
        return 180.0 / numTilesY(z);
    }

    /** Returns {@code [minLon, minLat, maxLon, maxLat]} for EPSG:4326 tile {@code (z, x, y)}. */
    public static double[] tileBbox(int z, int x, int y) {
        double deg = tileDegSpan(z);
        double minLon = -180.0 + x * deg;
        double minLat = -90.0 + y * deg;
        return new double[]{minLon, minLat, minLon + deg, minLat + deg};
    }

    public static String buildWmsGetMapUrl(String baseUrl, String layers, String format,
                                           double minLon, double minLat, double maxLon, double maxLat) {
        String trimmed = baseUrl.trim();
        String sep = trimmed.contains("?")
                ? ((trimmed.endsWith("?") || trimmed.endsWith("&")) ? "" : "&")
                : "?";
        return String.format(Locale.US,
                "%s%sSERVICE=WMS&VERSION=1.1.1&REQUEST=GetMap&LAYERS=%s&STYLES=&SRS=EPSG:4326&BBOX=%.7f,%.7f,%.7f,%.7f&WIDTH=%d&HEIGHT=%d&FORMAT=%s",
                trimmed, sep, encodeLayerParam(layers.trim()),
                minLon, minLat, maxLon, maxLat, TILE_PX, TILE_PX, format);
    }

    private static String encodeLayerParam(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xFF;
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.' || c == ',' || c == ':') {
                sb.append((char) c);
            } else if (c == ' ') {
                sb.append("%20");
            } else {
                sb.append(String.format(Locale.US, "%%%02X", c));
            }
        }
        return sb.toString();
    }

    public List<GeoFeature> featuresForScale(double metersPerPixel) {
        List<GeoFeature> cw = coarseWorld;
        List<GeoFeature> det = detailedGeo;
        if (metersPerPixel > 2_200.0 && !cw.isEmpty()) {
            return cw;
        }
        return !det.isEmpty() ? det : cw;
    }

    public String getGeoSummary() {
        return geoSummary;
    }

    public String getLastWmsError() {
        return lastWmsError;
    }

    public TileSample getOrRequestWmsTile(TileKey key, String baseUrl, String layers, String format) {
        BufferedImage exact = tileCache.get(key);
        if (exact != null) {
            return new TileSample(exact, 0, 0, exact.getWidth(), exact.getHeight());
        }

        long now = System.currentTimeMillis();
        Long cooldown = failedUntilMs.get(key);
        if ((cooldown == null || now >= cooldown) && inFlight.add(key)) {
            double[] bbox = tileBbox(key.z, key.x, key.y);
            String url = buildWmsGetMapUrl(baseUrl, layers, format, bbox[0], bbox[1], bbox[2], bbox[3]);
            tileExecutor.execute(() -> fetchWmsTileWorker(key, url));
        }

        // Parent tile sub-quadrant fallback up to 3 levels above so zoom transitions never flash blank
        for (int up = 1; up <= 3; up++) {
            if (key.z < up) break;
            int pz = key.z - up;
            int div = 1 << up;
            int px = Math.floorDiv(key.x, div);
            int py = Math.floorDiv(key.y, div);
            BufferedImage parent = tileCache.get(new TileKey(key.layerId, pz, px, py));
            if (parent != null) {
                int subX = Math.floorMod(key.x, div);
                int subY = Math.floorMod(key.y, div);
                int pw = parent.getWidth();
                int ph = parent.getHeight();
                int sx0 = (subX * pw) / div;
                int sx1 = ((subX + 1) * pw) / div;
                // y=0 is South (-90), image row 0 is North (+90)
                int sy1 = ph - (subY * ph) / div;
                int sy0 = ph - ((subY + 1) * ph) / div;
                return new TileSample(parent, sx0, sy0, sx1, sy1);
            }
        }
        return null;
    }

    private void fetchWmsTileWorker(TileKey key, String url) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(8))
                    .header("User-Agent", "GOAT-Cast-FMV-Viewer/1.0")
                    .header("Accept", "image/png,image/jpeg,*/*")
                    .GET()
                    .build();
            HttpResponse<byte[]> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() != 200 || resp.body() == null || resp.body().length < 64) {
                throw new IllegalStateException("WMS HTTP " + resp.statusCode());
            }
            BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(resp.body()));
            if (decoded == null || decoded.getWidth() <= 0 || decoded.getHeight() <= 0) {
                throw new IllegalStateException("WMS returned non-image response");
            }
            BufferedImage argb = new BufferedImage(TILE_PX, TILE_PX, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g2 = argb.createGraphics();
            g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g2.drawImage(decoded, 0, 0, TILE_PX, TILE_PX, null);
            g2.dispose();

            tileCache.put(key, argb);
            failedUntilMs.remove(key);
            lastWmsError = null;
            onChangeRepaint.run();
        } catch (Exception ex) {
            failedUntilMs.put(key, System.currentTimeMillis() + FAILED_RETRY_MS);
            lastWmsError = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            onChangeRepaint.run();
        } finally {
            inFlight.remove(key);
        }
    }

    public static Path findExistingAssetPath(String relPath) {
        Path direct = Paths.get(relPath);
        if (Files.isRegularFile(direct)) {
            return direct;
        }
        try {
            URI codeUri = TacticalMapLayerEngine.class.getProtectionDomain().getCodeSource().getLocation().toURI();
            Path cur = Paths.get(codeUri).getParent();
            for (int i = 0; i < 4 && cur != null; i++) {
                Path candidate = cur.resolve(relPath);
                if (Files.isRegularFile(candidate)) {
                    return candidate;
                }
                cur = cur.getParent();
            }
        } catch (URISyntaxException | RuntimeException ignored) {
        }
        return null;
    }

    private void loadOfflineGeoJsonDatasets() {
        List<String> loaded = new ArrayList<>(2);
        Path worldPath = findExistingAssetPath("data/maps/world.geo.json");
        if (worldPath != null) {
            List<GeoFeature> wf = parseGeoJsonFile(worldPath);
            if (!wf.isEmpty()) {
                coarseWorld = wf;
                loaded.add("world");
                geoSummary = "Offline: world.geo.json";
                onChangeRepaint.run();
            }
        }

        Path countriesPath = findExistingAssetPath("data/maps/countries.geojson");
        if (countriesPath != null) {
            List<GeoFeature> cf = parseGeoJsonFile(countriesPath);
            if (!cf.isEmpty()) {
                detailedGeo = cf;
                loaded.add("countries(10m)");
                geoSummary = "Offline GeoJSON (" + String.join("+", loaded) + ")";
                onChangeRepaint.run();
                return;
            }
        }

        Path europePath = findExistingAssetPath("data/maps/europe.geo.json");
        if (europePath != null) {
            List<GeoFeature> ef = parseGeoJsonFile(europePath);
            if (!ef.isEmpty()) {
                detailedGeo = ef;
                loaded.add("europe");
                geoSummary = "Offline GeoJSON (" + String.join("+", loaded) + ")";
                onChangeRepaint.run();
            }
        }
        if (loaded.isEmpty()) {
            geoSummary = "No offline GeoJSON found in data/maps/";
        }
    }

    private static List<GeoFeature> parseGeoJsonFile(Path path) {
        try {
            String raw = Files.readString(path, StandardCharsets.UTF_8);
            JSONObject root = new JSONObject(raw);
            JSONArray features = root.optJSONArray("features");
            if (features == null) return List.of();

            List<GeoFeature> out = new ArrayList<>(features.length());
            for (int i = 0; i < features.length(); i++) {
                JSONObject feat = features.optJSONObject(i);
                if (feat == null) continue;
                JSONObject props = feat.optJSONObject("properties");
                String name = "";
                if (props != null) {
                    name = firstNonEmpty(
                            props.optString("name", ""),
                            props.optString("NAME_ENGL", ""),
                            props.optString("admin", ""),
                            props.optString("sovereignt", ""));
                }
                JSONObject geom = feat.optJSONObject("geometry");
                if (geom == null) continue;
                String gtype = geom.optString("type", "");
                JSONArray coords = geom.optJSONArray("coordinates");
                if (coords == null) continue;

                List<float[]> rings = new ArrayList<>();
                if ("Polygon".equals(gtype)) {
                    collectPolygonRings(coords, rings);
                } else if ("MultiPolygon".equals(gtype)) {
                    for (int p = 0; p < coords.length(); p++) {
                        JSONArray poly = coords.optJSONArray(p);
                        if (poly != null) collectPolygonRings(poly, rings);
                    }
                }
                if (rings.isEmpty()) continue;

                float minLat = 90f, maxLat = -90f, minLon = 180f, maxLon = -180f;
                float bestArea = -1f, lblLat = 0f, lblLon = 0f;

                for (float[] ring : rings) {
                    float rMinLa = 90f, rMaxLa = -90f, rMinLo = 180f, rMaxLo = -180f;
                    for (int k = 0; k + 1 < ring.length; k += 2) {
                        float lo = ring[k];
                        float la = ring[k + 1];
                        if (la < minLat) minLat = la;
                        if (la > maxLat) maxLat = la;
                        if (lo < minLon) minLon = lo;
                        if (lo > maxLon) maxLon = lo;
                        if (la < rMinLa) rMinLa = la;
                        if (la > rMaxLa) rMaxLa = la;
                        if (lo < rMinLo) rMinLo = lo;
                        if (lo > rMaxLo) rMaxLo = lo;
                    }
                    float area = (rMaxLa - rMinLa) * (rMaxLo - rMinLo);
                    if (area > bestArea) {
                        bestArea = area;
                        lblLat = 0.5f * (rMinLa + rMaxLa);
                        lblLon = 0.5f * (rMinLo + rMaxLo);
                    }
                }
                float spanDeg = (float) Math.hypot(maxLat - minLat, maxLon - minLon);
                out.add(new GeoFeature(name, minLat, maxLat, minLon, maxLon, lblLat, lblLon, spanDeg, rings));
            }
            return out;
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private static void collectPolygonRings(JSONArray polyRings, List<float[]> out) {
        for (int r = 0; r < polyRings.length(); r++) {
            JSONArray pts = polyRings.optJSONArray(r);
            if (pts == null || pts.length() < 3) continue;
            float[] buf = new float[pts.length() * 2];
            int count = 0;
            for (int i = 0; i < pts.length(); i++) {
                JSONArray pt = pts.optJSONArray(i);
                if (pt != null && pt.length() >= 2) {
                    double lo = pt.optDouble(0, Double.NaN);
                    double la = pt.optDouble(1, Double.NaN);
                    if (Double.isFinite(lo) && Double.isFinite(la)) {
                        buf[count++] = (float) lo;
                        buf[count++] = (float) la;
                    }
                }
            }
            if (count >= 6) {
                if (count < buf.length) {
                    float[] trimmed = new float[count];
                    System.arraycopy(buf, 0, trimmed, 0, count);
                    out.add(trimmed);
                } else {
                    out.add(buf);
                }
            }
        }
    }

    private static String firstNonEmpty(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) return c;
        }
        return "";
    }

    @Override
    public void close() {
        tileExecutor.shutdownNow();
    }
}
