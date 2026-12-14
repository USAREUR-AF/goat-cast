package io.goatcast.demo;

import io.goatcast.sdk.GoatCastListener;
import io.goatcast.sdk.GoatCastReceiver;
import io.goatcast.sdk.config.GoatReceiverConfig;
import io.goatcast.sdk.config.ZenohEndpointConfig;
import io.goatcast.sdk.stanag4609.FmvTelemetry;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTable;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.border.EmptyBorder;
import javax.swing.border.TitledBorder;
import javax.swing.table.DefaultTableModel;
import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.GridLayout;
import java.awt.Insets;
import java.awt.Point;
import java.awt.Polygon;
import java.awt.RenderingHints;
import java.awt.Stroke;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.AffineTransform;
import java.awt.geom.Path2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Demo Application 2: Subscribes to a GOAT Zenoh 1.x router (mTLS or TCP/WS) using
 * {@link GoatCastReceiver} and presents three live synchronized panels:
 * <ol>
 *   <li><b>Panel 1 (Video Panel)</b>: Real-time decoded STANAG 4609 H.264/H.265 video stream with HUD banner.</li>
 *   <li><b>Panel 2 (Simple Map Panel)</b>: Interactive 2D tactical map rendering the UAS aircraft heading,
 *       flight trail, 4-corner ground sensor footprint, boresight line, stare point, and VMTI targets.</li>
 *   <li><b>Panel 3 (Telemetry &amp; Stream Data Panel)</b>: Structured platform/sensor/footprint readout and
 *       live scrollable MISB ST 0601 / ST 0102 / ST 0903 KLV tag table.</li>
 * </ol>
 */
public final class GoatCastReceiverDemo {

    private static final Color BG_DARK = new Color(11, 16, 23);
    private static final Color PANEL_DARK = new Color(20, 27, 36);
    private static final Color FG_TEXT = new Color(226, 232, 240);
    private static final Color FG_MUTED = new Color(148, 163, 184);
    private static final Color ACCENT_CYAN = new Color(56, 189, 248);
    private static final Color ACCENT_GREEN = new Color(61, 204, 145);
    private static final Color ACCENT_AMBER = new Color(251, 191, 36);
    private static final DateTimeFormatter UTC_FMT =
            DateTimeFormatter.ofPattern("HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private static final class PerUasViewState {
        volatile BufferedImage latestFrame;
        volatile FmvTelemetry latestTelemetry;
        volatile long frameCount = 0L;
        volatile double measuredFps = 0.0;
        volatile long lastActivityMs = System.currentTimeMillis();
        long fpsWindowStartMs = System.currentTimeMillis();
        long fpsWindowFrames = 0L;
        final Deque<double[]> trailLatLon = new ArrayDeque<>(400);

        synchronized void recordPosition(double lat, double lon) {
            if (!Double.isFinite(lat) || !Double.isFinite(lon)) return;
            if (!trailLatLon.isEmpty()) {
                double[] last = trailLatLon.peekLast();
                if (Math.hypot(lat - last[0], lon - last[1]) < 0.00004) {
                    return;
                }
            }
            if (trailLatLon.size() >= 400) {
                trailLatLon.removeFirst();
            }
            trailLatLon.addLast(new double[]{lat, lon});
        }

        synchronized List<double[]> snapshotTrail() {
            return new ArrayList<>(trailLatLon);
        }
    }

    private JFrame frame;
    private JTextField endpointField;
    private JTextField videoKeyField;
    private JCheckBox subKlvBox;
    private JTextField klvKeyField;
    private JTextField rootCaField;
    private JTextField clientCertField;
    private JTextField clientKeyField;
    private JCheckBox verifyHostBox;
    private JCheckBox trustCertBox;
    private JComboBox<String> uasSelector;
    private JButton connectBtn;
    private JLabel connBadge;

    private VideoStreamPanel videoPanel;
    private SimpleUasMapPanel mapPanel;
    private TelemetryInspectorPanel telemetryPanel;

    private final ConcurrentHashMap<String, PerUasViewState> uasStates = new ConcurrentHashMap<>();
    private volatile String selectedUasId = null;
    private volatile GoatCastReceiver receiver;

    public static void main(String[] args) {
        String ep = argValue(args, "--endpoint", null);
        boolean auto = hasFlag(args, "--connect");
        SwingUtilities.invokeLater(() -> launchGui(ep, auto, true));
    }

    public static GoatCastReceiverDemo launchGui(String initialEndpoint, boolean autoConnect) {
        return launchGui(initialEndpoint, autoConnect, false);
    }

    public static GoatCastReceiverDemo launchGui(String initialEndpoint, boolean autoConnect, boolean standaloneProcess) {
        GoatCastReceiverDemo app = new GoatCastReceiverDemo();
        app.buildAndShowGui(initialEndpoint, standaloneProcess);
        if (autoConnect) {
            SwingUtilities.invokeLater(app::connectReceiver);
        }
        return app;
    }

    private void buildAndShowGui(String initialEndpoint, boolean standaloneProcess) {
        frame = new JFrame("GOAT-Cast 3-Panel Receiver Demo (Video + Tactical Map + MISB Telemetry)");
        DemoIcons.applySubscriberIcons(frame, standaloneProcess);
        frame.setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
        frame.setSize(1480, 840);
        frame.setLocationByPlatform(true);

        JPanel root = new JPanel(new BorderLayout(8, 8));
        root.setBackground(BG_DARK);
        root.setBorder(new EmptyBorder(8, 10, 8, 10));

        // Top Connection & Subscription Bar
        root.add(buildTopConnectionPanel(initialEndpoint), BorderLayout.NORTH);

        // 3 Synchronized Panels:
        // Left: Panel 1 (Live Video)
        // Center: Panel 2 (Simple UAS Map)
        // Right: Panel 3 (Telemetry & KLV Data)
        videoPanel = new VideoStreamPanel();
        mapPanel = new SimpleUasMapPanel();
        telemetryPanel = new TelemetryInspectorPanel();

        JSplitPane leftCenterSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, videoPanel, mapPanel);
        leftCenterSplit.setResizeWeight(0.47);
        leftCenterSplit.setDividerLocation(460);
        leftCenterSplit.setDividerSize(6);
        leftCenterSplit.setBorder(null);

        JSplitPane mainSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, leftCenterSplit, telemetryPanel);
        mainSplit.setResizeWeight(0.67);
        mainSplit.setDividerLocation(990);
        mainSplit.setDividerSize(6);
        mainSplit.setBorder(null);

        root.add(mainSplit, BorderLayout.CENTER);
        frame.setContentPane(root);

        Timer repaintTimer = new Timer(66, e -> refreshAllPanels()); // ~15 Hz UI/map/table refresh; video repaints immediately on frame
        repaintTimer.start();

        frame.addWindowListener(new java.awt.event.WindowAdapter() {
            @Override
            public void windowClosing(java.awt.event.WindowEvent e) {
                repaintTimer.stop();
                disconnectReceiver();
                if (mapPanel != null) {
                    mapPanel.shutdown();
                }
            }
        });

        frame.setVisible(true);
    }

    private JPanel buildTopConnectionPanel(String initialEndpoint) {
        JPanel p = new JPanel(new GridBagLayout());
        p.setBackground(PANEL_DARK);
        p.setBorder(BorderFactory.createCompoundBorder(
                titledBorder("GOAT Zenoh 1.x mTLS Subscription"),
                new EmptyBorder(4, 8, 6, 8)));

        GridBagConstraints gc = new GridBagConstraints();
        gc.insets = new Insets(2, 4, 2, 4);
        gc.fill = GridBagConstraints.HORIZONTAL;
        gc.anchor = GridBagConstraints.WEST;

        endpointField = darkField(initialEndpoint != null ? initialEndpoint : "tls/127.0.0.1:7447", 20);
        videoKeyField = darkField(GoatReceiverConfig.DEFAULT_VIDEO_KEY_EXPR, 34);
        subKlvBox = darkCheck("Companion KLV:", true);
        klvKeyField = darkField(GoatReceiverConfig.DEFAULT_KLV_KEY_EXPR, 32);

        connBadge = new JLabel("DISCONNECTED");
        connBadge.setForeground(FG_MUTED);
        connBadge.setFont(new Font("Monospaced", Font.BOLD, 12));

        connectBtn = new JButton("Connect & Subscribe");
        connectBtn.setBackground(new Color(22, 101, 52));
        connectBtn.setForeground(Color.WHITE);
        connectBtn.setFocusPainted(false);
        connectBtn.setFont(new Font("SansSerif", Font.BOLD, 12));
        connectBtn.addActionListener(e -> {
            if (receiver != null) {
                disconnectReceiver();
            } else {
                connectReceiver();
            }
        });

        // Row 0: Subscriber 32px Icon + Endpoint + Video Topic + Companion KLV + Connect button
        JPanel row0 = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        row0.setOpaque(false);
        JLabel subIconLbl = new JLabel(DemoIcons.subscriberIcon32());
        row0.add(subIconLbl);
        row0.add(darkLabel("Endpoint:"));
        row0.add(endpointField);
        row0.add(darkLabel("Video Key:"));
        row0.add(videoKeyField);
        row0.add(subKlvBox);
        row0.add(klvKeyField);
        row0.add(connectBtn);
        row0.add(connBadge);

        gc.gridx = 0;
        gc.gridy = 0;
        gc.weightx = 1.0;
        p.add(row0, gc);

        // Row 1: mTLS Certificates + Stream Selector
        rootCaField = darkField(defaultIfExists("certs/ca.pem"), 16);
        clientCertField = darkField(defaultIfExists("certs/receiver.pem"), 20);
        clientKeyField = darkField(defaultIfExists("certs/receiver.key"), 20);
        verifyHostBox = darkCheck("Verify Host", false);
        trustCertBox = darkCheck("Trust Server Cert", false);

        uasSelector = new JComboBox<>();
        uasSelector.setPreferredSize(new Dimension(145, 24));
        uasSelector.addActionListener(e -> {
            Object sel = uasSelector.getSelectedItem();
            if (sel != null) {
                selectedUasId = sel.toString();
                mapPanel.requestAutoFitOnce();
            }
        });

        JPanel row1 = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        row1.setOpaque(false);
        row1.add(darkLabel("CA:"));
        row1.add(rootCaField);
        row1.add(browseBtn(rootCaField));
        row1.add(darkLabel("Cert:"));
        row1.add(clientCertField);
        row1.add(browseBtn(clientCertField));
        row1.add(darkLabel("Key:"));
        row1.add(clientKeyField);
        row1.add(browseBtn(clientKeyField));
        row1.add(verifyHostBox);
        row1.add(trustCertBox);
        row1.add(darkLabel("Active UAS:"));
        row1.add(uasSelector);

        gc.gridy = 1;
        p.add(row1, gc);
        return p;
    }

    public void connectReceiver() {
        if (receiver != null) return;
        ZenohEndpointConfig zenohCfg = ZenohEndpointConfig.builder()
                .endpoint(endpointField.getText().trim())
                .rootCaCertPath(rootCaField.getText().trim())
                .clientCertPath(clientCertField.getText().trim())
                .clientKeyPath(clientKeyField.getText().trim())
                .verifyHostname(verifyHostBox.isSelected())
                .trustServerCert(trustCertBox.isSelected())
                .build();

        GoatReceiverConfig rxCfg = GoatReceiverConfig.builder()
                .zenoh(zenohCfg)
                .videoKeyExpr(videoKeyField.getText().trim())
                .subscribeCompanionKlv(subKlvBox.isSelected())
                .klvKeyExpr(klvKeyField.getText().trim())
                .subscribeTelemetryJson(true)
                .terrainRayCastFallback(true)
                .decodeVideoFrames(true)
                .build();

        GoatCastReceiver rx = new GoatCastReceiver(rxCfg);
        rx.addListener(new GoatCastListener() {
            @Override
            public void onConnectionStateChanged(boolean connected, String detail) {
                SwingUtilities.invokeLater(() -> {
                    connBadge.setText(connected ? "CONNECTED" : "DISCONNECTED");
                    connBadge.setForeground(connected ? ACCENT_GREEN : new Color(248, 113, 113));
                });
            }

            @Override
            public void onTelemetry(String uasId, FmvTelemetry telemetry) {
                PerUasViewState st = ensureUasRegistered(uasId);
                st.latestTelemetry = telemetry;
                if (telemetry.hasValidOwnshipPosition()) {
                    st.recordPosition(telemetry.sensorLat, telemetry.sensorLon);
                }
            }

            @Override
            public void onVideoFrame(String uasId, BufferedImage image, long pts90k, FmvTelemetry latestTelemetry) {
                PerUasViewState st = ensureUasRegistered(uasId);
                st.latestFrame = image;
                st.frameCount++;
                st.fpsWindowFrames++;
                long now = System.currentTimeMillis();
                long elapsed = now - st.fpsWindowStartMs;
                if (elapsed >= 1000L) {
                    st.measuredFps = (st.fpsWindowFrames * 1000.0) / elapsed;
                    st.fpsWindowFrames = 0L;
                    st.fpsWindowStartMs = now;
                }
                if (latestTelemetry != null) {
                    st.latestTelemetry = latestTelemetry;
                }
                if (uasId.equals(selectedUasId)) {
                    videoPanel.repaint();
                }
            }
        });

        this.receiver = rx;
        connectBtn.setText("Disconnect");
        connectBtn.setBackground(new Color(153, 27, 27));
        connBadge.setText("CONNECTING...");
        connBadge.setForeground(ACCENT_AMBER);

        Thread starter = new Thread(() -> {
            try {
                rx.start();
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> {
                    connBadge.setText("ERROR");
                    connBadge.setForeground(new Color(248, 113, 113));
                    JOptionPane.showMessageDialog(frame, ex.getMessage(), "Zenoh Subscribe Error", JOptionPane.ERROR_MESSAGE);
                });
            }
        }, "goat-cast-rx-starter");
        starter.setDaemon(true);
        starter.start();
    }

    public void disconnectReceiver() {
        GoatCastReceiver rx = this.receiver;
        this.receiver = null;
        if (rx != null) {
            rx.close();
        }
        if (connectBtn != null) {
            connectBtn.setText("Connect & Subscribe");
            connectBtn.setBackground(new Color(22, 101, 52));
        }
        if (connBadge != null) {
            connBadge.setText("DISCONNECTED");
            connBadge.setForeground(FG_MUTED);
        }
    }

    private PerUasViewState ensureUasRegistered(String uasId) {
        long now = System.currentTimeMillis();
        PerUasViewState state = uasStates.computeIfAbsent(uasId, id -> {
            PerUasViewState created = new PerUasViewState();
            SwingUtilities.invokeLater(() -> {
                boolean exists = false;
                for (int i = 0; i < uasSelector.getItemCount(); i++) {
                    if (id.equals(uasSelector.getItemAt(i))) {
                        exists = true;
                        break;
                    }
                }
                if (!exists) {
                    uasSelector.addItem(id);
                    if (selectedUasId == null) {
                        selectedUasId = id;
                        uasSelector.setSelectedItem(id);
                        mapPanel.requestAutoFitOnce();
                    }
                }
            });
            return created;
        });

        String curSel = selectedUasId;
        if (curSel != null && !curSel.equals(uasId)) {
            PerUasViewState prev = uasStates.get(curSel);
            if (prev == null || (now - prev.lastActivityMs) > 2_000L) {
                selectedUasId = uasId;
                SwingUtilities.invokeLater(() -> {
                    uasSelector.setSelectedItem(uasId);
                    mapPanel.requestAutoFitOnce();
                });
            }
        }
        state.lastActivityMs = now;
        return state;
    }

    private PerUasViewState currentUasState() {
        String id = selectedUasId;
        return id != null ? uasStates.get(id) : null;
    }

    private void refreshAllPanels() {
        videoPanel.repaint();
        mapPanel.repaint();
        telemetryPanel.refreshFromState(selectedUasId, currentUasState(), receiver);
    }

    // =========================================================================
    // PANEL 1: Live Decoded STANAG 4609 Video Panel
    // =========================================================================
    private final class VideoStreamPanel extends JPanel {
        VideoStreamPanel() {
            setBackground(new Color(6, 9, 14));
            setBorder(titledBorder("Panel 1: Live STANAG 4609 Video Stream"));
            setPreferredSize(new Dimension(520, 480));
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

            Insets ins = getInsets();
            int x0 = ins.left;
            int y0 = ins.top;
            int w = getWidth() - ins.left - ins.right;
            int h = getHeight() - ins.top - ins.bottom;

            PerUasViewState st = currentUasState();
            BufferedImage img = st != null ? st.latestFrame : null;
            FmvTelemetry tel = st != null ? st.latestTelemetry : null;

            // Top HUD bar
            int hudH = 28;
            g2.setColor(new Color(20, 27, 36));
            g2.fillRect(x0, y0, w, hudH);
            String cs = tel != null ? tel.displayCallsign() : (selectedUasId != null ? selectedUasId : "Waiting for stream...");
            g2.setColor(ACCENT_CYAN);
            g2.setFont(new Font("SansSerif", Font.BOLD, 12));
            g2.drawString("UAS: " + cs, x0 + 10, y0 + 18);

            String cls = (tel != null && tel.classification != null && !tel.classification.isBlank())
                    ? tel.classification.toUpperCase(Locale.ROOT) : "UNCLASSIFIED";
            Color clsBg = cls.contains("SECRET") ? new Color(153, 27, 27) : new Color(22, 101, 52);
            int clsW = g2.getFontMetrics().stringWidth(cls) + 14;
            g2.setColor(clsBg);
            g2.fillRoundRect(x0 + w - clsW - 8, y0 + 5, clsW, 18, 6, 6);
            g2.setColor(Color.WHITE);
            g2.setFont(new Font("SansSerif", Font.BOLD, 10));
            g2.drawString(cls, x0 + w - clsW - 1, y0 + 18);

            int stageY = y0 + hudH;
            int stageH = Math.max(10, h - hudH - 24);
            if (img != null) {
                double sx = (double) w / img.getWidth();
                double sy = (double) stageH / img.getHeight();
                double scale = Math.min(sx, sy);
                int dw = (int) Math.round(img.getWidth() * scale);
                int dh = (int) Math.round(img.getHeight() * scale);
                int dx = x0 + (w - dw) / 2;
                int dy = stageY + (stageH - dh) / 2;
                g2.drawImage(img, dx, dy, dw, dh, null);
            } else {
                g2.setColor(FG_MUTED);
                g2.setFont(new Font("SansSerif", Font.PLAIN, 13));
                String msg = receiver == null
                        ? "Click 'Connect & Subscribe' to receive STANAG 4609 video over Zenoh."
                        : "Subscribed. Waiting for first H.264 / H.265 IDR keyframe...";
                int mw = g2.getFontMetrics().stringWidth(msg);
                g2.drawString(msg, x0 + Math.max(12, (w - mw) / 2), stageY + stageH / 2);
            }

            // Bottom video metrics strip
            int botY = y0 + h - 24;
            g2.setColor(new Color(15, 21, 29));
            g2.fillRect(x0, botY, w, 24);
            g2.setColor(FG_MUTED);
            g2.setFont(new Font("Monospaced", Font.PLAIN, 11));
            String res = img != null ? (img.getWidth() + "x" + img.getHeight()) : "--";
            double fps = st != null ? st.measuredFps : 0.0;
            long fCnt = st != null ? st.frameCount : 0L;
            g2.drawString(String.format(Locale.US, "RES %s  |  FPS %.1f  |  FRAMES %d", res, fps, fCnt),
                    x0 + 10, botY + 16);

            g2.dispose();
        }
    }

    // =========================================================================
    // PANEL 2: Interactive 2D UAS Tactical Map Panel (WMS 1.1.1 + Offline GeoJSON)
    // =========================================================================
    private final class SimpleUasMapPanel extends JPanel {
        private static final double METERS_PER_DEG_LAT = 111_132.92;
        private static final Color OCEAN_BG = new Color(10, 19, 30);
        private static final Color LAND_BG = new Color(24, 37, 54);
        private static final Color DARK_HALO = new Color(8, 12, 18, 210);

        private double mapCenterLat = 54.2500;
        private double mapCenterLon = 22.8500;
        private double metersPerPixel = 1_800.0;
        private boolean autoFollow = true;
        private boolean showBorders = true;
        private boolean pendingAutoFit = true;
        private Point lastDragPt;

        private final TacticalMapLayerEngine layerEngine;
        private final JComboBox<TacticalMapLayerEngine.MapBaseSource> baseCombo;
        private final JCheckBox bordersCb;
        private final JCheckBox followCb;
        private final JTextField customWmsUrlField;
        private final JTextField customWmsLayersField;
        private final JPanel topControlsWrap;
        private final JPanel customWmsRow;

        SimpleUasMapPanel() {
            setLayout(new BorderLayout());
            setBackground(OCEAN_BG);
            setBorder(titledBorder("Panel 2: UAS Presentation & Sensor Footprint Map"));
            setPreferredSize(new Dimension(440, 480));

            layerEngine = new TacticalMapLayerEngine(() -> SwingUtilities.invokeLater(this::repaint));

            topControlsWrap = new JPanel();
            topControlsWrap.setLayout(new javax.swing.BoxLayout(topControlsWrap, javax.swing.BoxLayout.Y_AXIS));
            topControlsWrap.setBackground(new Color(14, 21, 31));

            JPanel overlayBar = new JPanel(new FlowLayout(FlowLayout.LEFT, 5, 3));
            overlayBar.setOpaque(false);
            overlayBar.add(darkLabel("Base:"));

            baseCombo = new JComboBox<>(TacticalMapLayerEngine.MapBaseSource.values());
            baseCombo.setSelectedItem(TacticalMapLayerEngine.MapBaseSource.WMS_OSM);
            baseCombo.setBackground(new Color(24, 34, 48));
            baseCombo.setForeground(FG_TEXT);
            baseCombo.setFont(new Font("SansSerif", Font.PLAIN, 11));

            bordersCb = darkCheck("Borders", true);
            bordersCb.addActionListener(e -> {
                showBorders = bordersCb.isSelected();
                repaint();
            });

            followCb = darkCheck("Auto-Follow", true);
            followCb.addActionListener(e -> {
                autoFollow = followCb.isSelected();
                repaint();
            });

            JButton centerBtn = new JButton("Center on Source");
            centerBtn.setBackground(new Color(30, 58, 138));
            centerBtn.setForeground(Color.WHITE);
            centerBtn.setFocusPainted(false);
            centerBtn.setFont(new Font("SansSerif", Font.BOLD, 11));
            centerBtn.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createLineBorder(ACCENT_CYAN),
                    new EmptyBorder(2, 8, 2, 8)));
            centerBtn.setToolTipText("Center and zoom the map to fit the UAS and its ground sensor footprint");
            centerBtn.addActionListener(e -> {
                PerUasViewState st = currentUasState();
                FmvTelemetry tel = st != null ? st.latestTelemetry : null;
                Insets ins = getInsets();
                int cw = getWidth() - ins.left - ins.right;
                int ch = getHeight() - ins.top - ins.bottom - topControlsWrap.getHeight();
                if (tel == null || !centerOnSource(tel, cw, ch)) {
                    pendingAutoFit = true;
                }
                repaint();
            });

            overlayBar.add(baseCombo);
            overlayBar.add(bordersCb);
            overlayBar.add(followCb);
            overlayBar.add(centerBtn);

            customWmsRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 5, 2));
            customWmsRow.setOpaque(false);
            customWmsUrlField = darkField("https://ows.terrestris.de/osm/service", 22);
            customWmsLayersField = darkField("OSM-WMS", 10);
            JButton applyWmsBtn = new JButton("Apply");
            applyWmsBtn.setBackground(new Color(30, 41, 59));
            applyWmsBtn.setForeground(FG_TEXT);
            applyWmsBtn.setFocusPainted(false);
            applyWmsBtn.setFont(new Font("SansSerif", Font.PLAIN, 11));
            applyWmsBtn.addActionListener(e -> repaint());
            customWmsRow.add(darkLabel("WMS URL:"));
            customWmsRow.add(customWmsUrlField);
            customWmsRow.add(darkLabel("Layers:"));
            customWmsRow.add(customWmsLayersField);
            customWmsRow.add(applyWmsBtn);
            customWmsRow.setVisible(false);

            baseCombo.addActionListener(e -> {
                boolean isCustom = baseCombo.getSelectedItem() == TacticalMapLayerEngine.MapBaseSource.WMS_CUSTOM;
                customWmsRow.setVisible(isCustom);
                revalidate();
                repaint();
            });

            topControlsWrap.add(overlayBar);
            topControlsWrap.add(customWmsRow);
            add(topControlsWrap, BorderLayout.NORTH);

            MouseAdapter ma = new MouseAdapter() {
                @Override
                public void mousePressed(MouseEvent e) {
                    lastDragPt = e.getPoint();
                }

                @Override
                public void mouseDragged(MouseEvent e) {
                    if (lastDragPt != null) {
                        int dx = e.getX() - lastDragPt.x;
                        int dy = e.getY() - lastDragPt.y;
                        lastDragPt = e.getPoint();
                        if (dx != 0 || dy != 0) {
                            double mPerDegLon = Math.max(1000.0, METERS_PER_DEG_LAT * Math.cos(Math.toRadians(mapCenterLat)));
                            mapCenterLon = wrapLon(mapCenterLon - (dx * metersPerPixel) / mPerDegLon);
                            mapCenterLat = clampLat(mapCenterLat + (dy * metersPerPixel) / METERS_PER_DEG_LAT);
                            autoFollow = false;
                            followCb.setSelected(false);
                            repaint();
                        }
                    }
                }

                @Override
                public void mouseWheelMoved(java.awt.event.MouseWheelEvent e) {
                    Insets ins = getInsets();
                    int topH = topControlsWrap.getHeight();
                    int x0 = ins.left;
                    int y0 = ins.top + topH;
                    int w = Math.max(1, getWidth() - ins.left - ins.right);
                    int h = Math.max(1, getHeight() - y0 - ins.bottom);
                    int cx = x0 + w / 2;
                    int cy = y0 + h / 2;

                    double[] anchor = screenToLatLon(e.getX(), e.getY(), cx, cy);
                    double factor = e.getPreciseWheelRotation() > 0 ? 1.18 : (1.0 / 1.18);
                    metersPerPixel = Math.max(0.25, Math.min(25_000.0, metersPerPixel * factor));

                    double mPerDegLon = Math.max(1000.0, METERS_PER_DEG_LAT * Math.cos(Math.toRadians(mapCenterLat)));
                    mapCenterLon = wrapLon(anchor[1] - ((e.getX() - cx) * metersPerPixel) / mPerDegLon);
                    mapCenterLat = clampLat(anchor[0] + ((e.getY() - cy) * metersPerPixel) / METERS_PER_DEG_LAT);
                    repaint();
                }
            };
            addMouseListener(ma);
            addMouseMotionListener(ma);
            addMouseWheelListener(ma);
        }

        void shutdown() {
            layerEngine.close();
        }

        void requestAutoFitOnce() {
            pendingAutoFit = true;
        }

        private static double clampLat(double lat) {
            return Math.max(-85.0, Math.min(85.0, lat));
        }

        private static double wrapLon(double lon) {
            while (lon > 180.0) lon -= 360.0;
            while (lon < -180.0) lon += 360.0;
            return lon;
        }

        private Point latLonToScreen(double lat, double lon, int cx, int cy) {
            double mPerDegLon = Math.max(1000.0, METERS_PER_DEG_LAT * Math.cos(Math.toRadians(mapCenterLat)));
            double eastM = (lon - mapCenterLon) * mPerDegLon;
            double northM = (lat - mapCenterLat) * METERS_PER_DEG_LAT;
            int sx = (int) Math.round(cx + eastM / metersPerPixel);
            int sy = (int) Math.round(cy - northM / metersPerPixel);
            return new Point(sx, sy);
        }

        private double[] screenToLatLon(int sx, int sy, int cx, int cy) {
            double mPerDegLon = Math.max(1000.0, METERS_PER_DEG_LAT * Math.cos(Math.toRadians(mapCenterLat)));
            double lon = wrapLon(mapCenterLon + ((sx - cx) * metersPerPixel) / mPerDegLon);
            double lat = clampLat(mapCenterLat - ((sy - cy) * metersPerPixel) / METERS_PER_DEG_LAT);
            return new double[]{lat, lon};
        }

        boolean centerOnSource(FmvTelemetry tel, int w, int h) {
            if (tel == null || w < 64 || h < 64) return false;
            List<double[]> pts = new ArrayList<>(8);
            if (tel.hasValidOwnshipPosition()) pts.add(new double[]{tel.sensorLat, tel.sensorLon});
            if (tel.hasValidFrameCenter()) pts.add(new double[]{tel.centerLat, tel.centerLon});
            if (tel.hasValidFootprintCorners()) {
                for (int i = 0; i < 4; i++) {
                    if (Double.isFinite(tel.cornerLats[i]) && Double.isFinite(tel.cornerLons[i])) {
                        pts.add(new double[]{tel.cornerLats[i], tel.cornerLons[i]});
                    }
                }
            }
            for (FmvTelemetry.VmtiTarget vt : tel.vmtiTargets) {
                if (Double.isFinite(vt.lat) && Double.isFinite(vt.lon)) {
                    pts.add(new double[]{vt.lat, vt.lon});
                }
            }
            if (pts.isEmpty()) return false;

            double minLat = 90, maxLat = -90, minLon = 180, maxLon = -180;
            for (double[] p : pts) {
                minLat = Math.min(minLat, p[0]);
                maxLat = Math.max(maxLat, p[0]);
                minLon = Math.min(minLon, p[1]);
                maxLon = Math.max(maxLon, p[1]);
            }
            mapCenterLat = clampLat(0.5 * (minLat + maxLat));
            mapCenterLon = wrapLon(0.5 * (minLon + maxLon));
            double spanNorthM = Math.max(350.0, (maxLat - minLat) * METERS_PER_DEG_LAT);
            double spanEastM = Math.max(350.0, (maxLon - minLon) * METERS_PER_DEG_LAT * Math.cos(Math.toRadians(mapCenterLat)));
            metersPerPixel = Math.max(0.5, Math.min(25_000.0,
                    Math.max(spanNorthM / Math.max(100, h * 0.58), spanEastM / Math.max(100, w * 0.58))));
            return true;
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);

            Insets ins = getInsets();
            int topH = topControlsWrap.getHeight();
            int x0 = ins.left;
            int y0 = ins.top + topH;
            int w = getWidth() - ins.left - ins.right;
            int h = getHeight() - y0 - ins.bottom;
            if (w <= 8 || h <= 8) {
                g2.dispose();
                return;
            }
            g2.clipRect(x0, y0, w, h);
            g2.setColor(OCEAN_BG);
            g2.fillRect(x0, y0, w, h);

            int cx = x0 + w / 2;
            int cy = y0 + h / 2;

            PerUasViewState st = currentUasState();
            FmvTelemetry tel = st != null ? st.latestTelemetry : null;

            if (tel != null) {
                if (pendingAutoFit) {
                    if (centerOnSource(tel, w, h)) {
                        pendingAutoFit = false;
                    }
                } else if (autoFollow && tel.hasValidOwnshipPosition() && tel.hasValidFrameCenter()) {
                    mapCenterLat = 0.5 * (tel.sensorLat + tel.centerLat);
                    mapCenterLon = 0.5 * (tel.sensorLon + tel.centerLon);
                } else if (autoFollow && tel.hasValidOwnshipPosition()) {
                    mapCenterLat = tel.sensorLat;
                    mapCenterLon = tel.sensorLon;
                }
            }

            TacticalMapLayerEngine.MapBaseSource baseSrc =
                    (TacticalMapLayerEngine.MapBaseSource) baseCombo.getSelectedItem();
            if (baseSrc == null) baseSrc = TacticalMapLayerEngine.MapBaseSource.WMS_OSM;

            // 1. Base Map Layer (Online WMS 1.1.1 Tiles or Offline GeoJSON Land Fill)
            boolean anyWmsDrawn = false;
            if (baseSrc.isWms()) {
                anyWmsDrawn = drawWmsTiles(g2, baseSrc, x0, y0, w, h, cx, cy);
            }
            if (!baseSrc.isWms() || !anyWmsDrawn) {
                drawOfflineGeoJsonLandAndBorders(g2, x0, y0, w, h, cx, cy, true);
            } else if (showBorders) {
                drawOfflineGeoJsonLandAndBorders(g2, x0, y0, w, h, cx, cy, false);
            }

            // 2. Tactical Lat/Lon Graticule Grid
            drawGraticule(g2, x0, y0, w, h, cx, cy, anyWmsDrawn);

            if (tel != null) {
                // 3. 4-Corner Ground Sensor Footprint Polygon
                if (tel.hasValidFootprintCorners()) {
                    Polygon poly = new Polygon();
                    for (int i = 0; i < 4; i++) {
                        Point p = latLonToScreen(tel.cornerLats[i], tel.cornerLons[i], cx, cy);
                        poly.addPoint(p.x, p.y);
                    }
                    g2.setColor(new Color(56, 189, 248, 55));
                    g2.fillPolygon(poly);
                    g2.setColor(DARK_HALO);
                    g2.setStroke(new BasicStroke(3.8f));
                    g2.drawPolygon(poly);
                    g2.setColor(new Color(56, 189, 248, 240));
                    g2.setStroke(new BasicStroke(2.2f));
                    g2.drawPolygon(poly);
                }

                // 4. Dashed Boresight Line & Stare Point
                if (tel.hasValidOwnshipPosition() && tel.hasValidFrameCenter()) {
                    Point pUas = latLonToScreen(tel.sensorLat, tel.sensorLon, cx, cy);
                    Point pCtr = latLonToScreen(tel.centerLat, tel.centerLon, cx, cy);
                    Stroke prev = g2.getStroke();
                    g2.setColor(DARK_HALO);
                    g2.setStroke(new BasicStroke(3.4f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER,
                            10f, new float[]{6f, 5f}, 0f));
                    g2.drawLine(pUas.x, pUas.y, pCtr.x, pCtr.y);
                    g2.setColor(ACCENT_AMBER);
                    g2.setStroke(new BasicStroke(1.8f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER,
                            10f, new float[]{6f, 5f}, 0f));
                    g2.drawLine(pUas.x, pUas.y, pCtr.x, pCtr.y);
                    g2.setStroke(prev);

                    g2.setColor(DARK_HALO);
                    g2.setStroke(new BasicStroke(3.0f));
                    g2.drawOval(pCtr.x - 5, pCtr.y - 5, 10, 10);
                    g2.setColor(ACCENT_AMBER);
                    g2.setStroke(new BasicStroke(1.8f));
                    g2.drawLine(pCtr.x - 7, pCtr.y, pCtr.x + 7, pCtr.y);
                    g2.drawLine(pCtr.x, pCtr.y - 7, pCtr.x, pCtr.y + 7);
                    g2.drawOval(pCtr.x - 4, pCtr.y - 4, 8, 8);
                }

                // 5. MISB ST 0903 VMTI Ground Targets
                for (FmvTelemetry.VmtiTarget vt : tel.vmtiTargets) {
                    Point pt = latLonToScreen(vt.lat, vt.lon, cx, cy);
                    Polygon dia = new Polygon(
                            new int[]{pt.x, pt.x + 7, pt.x, pt.x - 7},
                            new int[]{pt.y - 7, pt.y, pt.y + 7, pt.y}, 4);
                    g2.setColor(new Color(249, 115, 22, 225));
                    g2.fillPolygon(dia);
                    g2.setColor(Color.WHITE);
                    g2.setStroke(new BasicStroke(1.3f));
                    g2.drawPolygon(dia);
                    drawPillString(g2, "VMTI-" + vt.targetId, pt.x + 10, pt.y + 4,
                            new Font("Monospaced", Font.BOLD, 10), ACCENT_AMBER, DARK_HALO);
                }

                // 6. UAS Flight Trail
                List<double[]> trail = st.snapshotTrail();
                if (trail.size() >= 2) {
                    Path2D trailPath = new Path2D.Double();
                    boolean first = true;
                    for (double[] ll : trail) {
                        Point curPt = latLonToScreen(ll[0], ll[1], cx, cy);
                        if (first) {
                            trailPath.moveTo(curPt.x, curPt.y);
                            first = false;
                        } else {
                            trailPath.lineTo(curPt.x, curPt.y);
                        }
                    }
                    g2.setColor(new Color(8, 12, 18, 165));
                    g2.setStroke(new BasicStroke(3.4f));
                    g2.draw(trailPath);
                    g2.setColor(new Color(61, 204, 145, 215));
                    g2.setStroke(new BasicStroke(2.0f));
                    g2.draw(trailPath);
                }

                // 7. Rotated UAS Aircraft Symbol + High-Contrast Datablock
                if (tel.hasValidOwnshipPosition()) {
                    Point pUas = latLonToScreen(tel.sensorLat, tel.sensorLon, cx, cy);
                    double hdgRad = Math.toRadians(Double.isFinite(tel.headingDeg) ? tel.headingDeg : 0.0);
                    AffineTransform oldTx = g2.getTransform();
                    g2.translate(pUas.x, pUas.y);
                    g2.rotate(hdgRad);

                    Path2D uavShape = new Path2D.Double();
                    uavShape.moveTo(0, -14);
                    uavShape.lineTo(3, -3);
                    uavShape.lineTo(14, 1);
                    uavShape.lineTo(14, 4);
                    uavShape.lineTo(3, 2);
                    uavShape.lineTo(2, 10);
                    uavShape.lineTo(6, 12);
                    uavShape.lineTo(-6, 12);
                    uavShape.lineTo(-2, 10);
                    uavShape.lineTo(-3, 2);
                    uavShape.lineTo(-14, 4);
                    uavShape.lineTo(-14, 1);
                    uavShape.lineTo(-3, -3);
                    uavShape.closePath();

                    g2.setColor(ACCENT_GREEN);
                    g2.fill(uavShape);
                    g2.setColor(new Color(8, 12, 18));
                    g2.setStroke(new BasicStroke(1.5f));
                    g2.draw(uavShape);
                    g2.setTransform(oldTx);

                    drawPillString(g2, tel.displayCallsign(), pUas.x + 16, pUas.y - 3,
                            new Font("Monospaced", Font.BOLD, 11), ACCENT_GREEN, DARK_HALO);
                    drawPillString(g2, String.format(Locale.US, "%.0fm MSL  %.0f deg",
                                    tel.effectiveAltM(), Double.isFinite(tel.headingDeg) ? tel.headingDeg : 0.0),
                            pUas.x + 16, pUas.y + 12,
                            new Font("Monospaced", Font.PLAIN, 10), FG_TEXT, DARK_HALO);
                }
            }

            // Scale bar & center coordinate footer
            drawScaleBarAndFooter(g2, x0, y0, w, h, baseSrc, anyWmsDrawn);
            g2.dispose();
        }

        private boolean drawWmsTiles(Graphics2D g2, TacticalMapLayerEngine.MapBaseSource src,
                                     int x0, int y0, int w, int h, int cx, int cy) {
            String url = src == TacticalMapLayerEngine.MapBaseSource.WMS_CUSTOM
                    ? customWmsUrlField.getText().trim() : src.presetUrl;
            String layers = src == TacticalMapLayerEngine.MapBaseSource.WMS_CUSTOM
                    ? customWmsLayersField.getText().trim() : src.presetLayers;
            String fmt = src.format != null ? src.format : "image/png";
            if (url == null || url.isEmpty() || layers == null || layers.isEmpty()) {
                return false;
            }
            String layerId = "wms:" + layers + "@" + url;

            double desiredDeg = (256.0 * metersPerPixel) / METERS_PER_DEG_LAT;
            int z = Math.max(1, Math.min(17, (int) Math.round(Math.log(180.0 / Math.max(1e-6, desiredDeg)) / Math.log(2.0))));
            int numX = TacticalMapLayerEngine.numTilesX(z);
            int numY = TacticalMapLayerEngine.numTilesY(z);
            double degStep = TacticalMapLayerEngine.tileDegSpan(z);

            double[] tl = screenToLatLon(x0, y0, cx, cy);
            double[] br = screenToLatLon(x0 + w, y0 + h, cx, cy);
            double minLat = Math.max(-89.999, Math.min(tl[0], br[0]));
            double maxLat = Math.min(89.999, Math.max(tl[0], br[0]));
            double minLon = Math.max(-179.999, Math.min(tl[1], br[1]));
            double maxLon = Math.min(179.999, Math.max(tl[1], br[1]));

            int tx0 = Math.max(0, Math.min(numX - 1, (int) Math.floor((minLon + 180.0) / degStep)));
            int tx1 = Math.max(0, Math.min(numX - 1, (int) Math.floor((maxLon + 180.0) / degStep)));
            int ty0 = Math.max(0, Math.min(numY - 1, (int) Math.floor((minLat + 90.0) / degStep)));
            int ty1 = Math.max(0, Math.min(numY - 1, (int) Math.floor((maxLat + 90.0) / degStep)));

            boolean anyDrawn = false;
            for (int ty = ty0; ty <= ty1; ty++) {
                for (int tx = tx0; tx <= tx1; tx++) {
                    double[] bbox = TacticalMapLayerEngine.tileBbox(z, tx, ty);
                    Point pTl = latLonToScreen(bbox[3], bbox[0], cx, cy);
                    Point pBr = latLonToScreen(bbox[1], bbox[2], cx, cy);
                    if (pBr.x < x0 || pTl.x > x0 + w || pBr.y < y0 || pTl.y > y0 + h) {
                        continue;
                    }
                    TacticalMapLayerEngine.TileKey key = new TacticalMapLayerEngine.TileKey(layerId, z, tx, ty);
                    TacticalMapLayerEngine.TileSample sample = layerEngine.getOrRequestWmsTile(key, url, layers, fmt);
                    if (sample != null && sample.image != null) {
                        g2.drawImage(sample.image,
                                pTl.x, pTl.y, pBr.x + 1, pBr.y + 1,
                                sample.sx0, sample.sy0, sample.sx1, sample.sy1, null);
                        anyDrawn = true;
                    }
                }
            }

            if (anyDrawn && (src == TacticalMapLayerEngine.MapBaseSource.WMS_OSM
                    || src == TacticalMapLayerEngine.MapBaseSource.WMS_TOPO
                    || src == TacticalMapLayerEngine.MapBaseSource.WMS_EOX_OSM)) {
                // Slight tactical dim veil so green/cyan/amber overlays remain high-contrast
                g2.setColor(new Color(8, 13, 22, 36));
                g2.fillRect(x0, y0, w, h);
            }
            return anyDrawn;
        }

        private void drawOfflineGeoJsonLandAndBorders(Graphics2D g2, int x0, int y0, int w, int h,
                                                      int cx, int cy, boolean fillLand) {
            List<TacticalMapLayerEngine.GeoFeature> features = layerEngine.featuresForScale(metersPerPixel);
            if (features.isEmpty()) return;

            double[] tl = screenToLatLon(x0, y0, cx, cy);
            double[] br = screenToLatLon(x0 + w, y0 + h, cx, cy);
            float minLat = (float) Math.min(tl[0], br[0]);
            float maxLat = (float) Math.max(tl[0], br[0]);
            float minLon = (float) Math.min(tl[1], br[1]);
            float maxLon = (float) Math.max(tl[1], br[1]);

            Stroke borderStroke = new BasicStroke(fillLand ? 1.3f : 1.4f);
            Color borderColor = fillLand ? new Color(86, 118, 152) : new Color(56, 189, 248, 165);
            List<java.awt.Rectangle> labelRects = new ArrayList<>(32);
            Font lblFont = new Font("SansSerif", Font.BOLD, 10);

            for (TacticalMapLayerEngine.GeoFeature feat : features) {
                if (feat.maxLat < minLat || feat.minLat > maxLat || feat.maxLon < minLon || feat.minLon > maxLon) {
                    continue;
                }
                Path2D.Double path = new Path2D.Double(Path2D.WIND_EVEN_ODD);
                for (float[] ring : feat.rings) {
                    boolean started = false;
                    int lastSx = Integer.MIN_VALUE, lastSy = Integer.MIN_VALUE;
                    for (int k = 0; k + 1 < ring.length; k += 2) {
                        Point p = latLonToScreen(ring[k + 1], ring[k], cx, cy);
                        if (!started) {
                            path.moveTo(p.x, p.y);
                            started = true;
                            lastSx = p.x;
                            lastSy = p.y;
                        } else if (Math.abs(p.x - lastSx) + Math.abs(p.y - lastSy) >= 2) {
                            path.lineTo(p.x, p.y);
                            lastSx = p.x;
                            lastSy = p.y;
                        }
                    }
                    if (started) {
                        path.closePath();
                    }
                }
                if (fillLand) {
                    g2.setColor(LAND_BG);
                    g2.fill(path);
                }
                g2.setColor(borderColor);
                g2.setStroke(borderStroke);
                g2.draw(path);

                if (!feat.name.isEmpty()) {
                    double pxSpan = (feat.approxSpanDeg * METERS_PER_DEG_LAT) / metersPerPixel;
                    if (pxSpan >= 55.0) {
                        Point lp = latLonToScreen(feat.labelLat, feat.labelLon, cx, cy);
                        if (lp.x > x0 + 30 && lp.x < x0 + w - 30 && lp.y > y0 + 20 && lp.y < y0 + h - 30) {
                            java.awt.Rectangle box = new java.awt.Rectangle(lp.x - 38, lp.y - 8, 76, 16);
                            boolean overlaps = false;
                            for (java.awt.Rectangle r : labelRects) {
                                if (r.intersects(box)) {
                                    overlaps = true;
                                    break;
                                }
                            }
                            if (!overlaps) {
                                labelRects.add(box);
                                String up = feat.name.toUpperCase(Locale.ROOT);
                                g2.setFont(lblFont);
                                int tw = g2.getFontMetrics().stringWidth(up);
                                drawPillString(g2, up, lp.x - tw / 2, lp.y + 4, lblFont,
                                        new Color(203, 213, 225), new Color(10, 15, 23, 155));
                            }
                        }
                    }
                }
            }
        }

        private void drawGraticule(Graphics2D g2, int x0, int y0, int w, int h, int cx, int cy, boolean overWms) {
            double spanM = w * metersPerPixel;
            double stepDeg = spanM > 800_000 ? 5.0 : (spanM > 200_000 ? 1.0
                    : (spanM > 40_000 ? 0.1 : (spanM > 10_000 ? 0.02 : (spanM > 3_000 ? 0.01 : 0.005))));

            double minLat = Math.max(-85.0, mapCenterLat - (h * metersPerPixel) / METERS_PER_DEG_LAT);
            double maxLat = Math.min(85.0, mapCenterLat + (h * metersPerPixel) / METERS_PER_DEG_LAT);
            double mPerLon = Math.max(1000.0, METERS_PER_DEG_LAT * Math.cos(Math.toRadians(mapCenterLat)));
            double minLon = Math.max(-180.0, mapCenterLon - (w * metersPerPixel) / mPerLon);
            double maxLon = Math.min(180.0, mapCenterLon + (w * metersPerPixel) / mPerLon);

            g2.setStroke(new BasicStroke(1.0f));
            Font gridFont = new Font("Monospaced", Font.PLAIN, 10);
            Color lineCol = overWms ? new Color(15, 23, 42, 70) : new Color(28, 42, 58);
            Color txtCol = new Color(186, 200, 218);
            Color pillBg = new Color(10, 15, 22, 165);

            double firstLat = Math.floor(minLat / stepDeg) * stepDeg;
            for (double lat = firstLat; lat <= maxLat; lat += stepDeg) {
                Point p = latLonToScreen(lat, mapCenterLon, cx, cy);
                if (p.y >= y0 + 14 && p.y <= y0 + h - 26) {
                    g2.setColor(lineCol);
                    g2.drawLine(x0, p.y, x0 + w, p.y);
                    char ns = lat >= 0 ? 'N' : 'S';
                    drawPillString(g2, String.format(Locale.US, "%.3f%c", Math.abs(lat), ns),
                            x0 + 6, p.y - 4, gridFont, txtCol, pillBg);
                }
            }

            double firstLon = Math.floor(minLon / stepDeg) * stepDeg;
            for (double lon = firstLon; lon <= maxLon; lon += stepDeg) {
                Point p = latLonToScreen(mapCenterLat, lon, cx, cy);
                if (p.x >= x0 + 20 && p.x <= x0 + w - 48) {
                    g2.setColor(lineCol);
                    g2.drawLine(p.x, y0, p.x, y0 + h - 22);
                    char ew = lon >= 0 ? 'E' : 'W';
                    drawPillString(g2, String.format(Locale.US, "%.3f%c", Math.abs(lon), ew),
                            p.x + 4, y0 + h - 28, gridFont, txtCol, pillBg);
                }
            }
        }

        private void drawScaleBarAndFooter(Graphics2D g2, int x0, int y0, int w, int h,
                                           TacticalMapLayerEngine.MapBaseSource baseSrc, boolean anyWmsDrawn) {
            int botY = y0 + h - 22;
            g2.setColor(new Color(12, 18, 26, 232));
            g2.fillRect(x0, botY, w, 22);

            double rawBarM = 90.0 * metersPerPixel;
            double niceM = rawBarM >= 500_000 ? 500_000 : (rawBarM >= 100_000 ? 100_000
                    : (rawBarM >= 20_000 ? 20_000 : (rawBarM >= 5000 ? 5000
                    : (rawBarM >= 1000 ? 1000 : (rawBarM >= 500 ? 500 : 100)))));
            int barPx = (int) Math.max(24, Math.min(150, Math.round(niceM / metersPerPixel)));

            int bx = x0 + 10;
            int by = botY + 13;
            g2.setColor(ACCENT_CYAN);
            g2.setStroke(new BasicStroke(2f));
            g2.drawLine(bx, by, bx + barPx, by);
            g2.drawLine(bx, by - 4, bx, by + 2);
            g2.drawLine(bx + barPx, by - 4, bx + barPx, by + 2);

            g2.setFont(new Font("Monospaced", Font.PLAIN, 10));
            String scaleLbl = niceM >= 1000 ? String.format(Locale.US, "%.0f km", niceM / 1000.0)
                    : String.format(Locale.US, "%.0f m", niceM);
            g2.drawString(scaleLbl, bx + barPx + 6, by + 2);

            String modeTag;
            if (!baseSrc.isWms()) {
                modeTag = layerEngine.getGeoSummary();
            } else if (anyWmsDrawn) {
                modeTag = baseSrc.label;
            } else if (layerEngine.getLastWmsError() != null) {
                modeTag = "WMS OFFLINE -> GEOJSON FALLBACK";
            } else {
                modeTag = "LOADING WMS...";
            }

            g2.setColor(FG_MUTED);
            String centerTxt = String.format(Locale.US, "%s  |  CTR %.4f, %.4f (drag=pan, wheel=zoom)",
                    modeTag, mapCenterLat, mapCenterLon);
            int tw = g2.getFontMetrics().stringWidth(centerTxt);
            g2.drawString(centerTxt, x0 + Math.max(150, w - tw - 8), by + 2);
        }

        private void drawPillString(Graphics2D g2, String text, int x, int yBaseline,
                                    Font font, Color fg, Color bg) {
            g2.setFont(font);
            java.awt.FontMetrics fm = g2.getFontMetrics();
            int tw = fm.stringWidth(text);
            int th = fm.getAscent();
            g2.setColor(bg);
            g2.fillRoundRect(x - 3, yBaseline - th - 1, tw + 6, th + fm.getDescent() + 2, 4, 4);
            g2.setColor(fg);
            g2.drawString(text, x, yBaseline);
        }
    }

    // =========================================================================
    // PANEL 3: Structured Telemetry & MISB ST 0601/0102/0903 KLV Data Panel
    // =========================================================================
    private static final class TelemetryInspectorPanel extends JPanel {
        private final JLabel callsignVal = valLabel();
        private final JLabel missionVal = valLabel();
        private final JLabel timeVal = valLabel();
        private final JLabel uasPosVal = valLabel();
        private final JLabel uasAttVal = valLabel();
        private final JLabel gimbalVal = valLabel();
        private final JLabel fovRangeVal = valLabel();
        private final JLabel stareVal = valLabel();
        private final JLabel fpSrcVal = valLabel();
        private final JLabel vmtiVal = valLabel();
        private final JLabel rxStatsVal = valLabel();
        private final DefaultTableModel klvTableModel;
        private String lastKlvSig = "";

        TelemetryInspectorPanel() {
            setLayout(new BorderLayout(6, 6));
            setBackground(PANEL_DARK);
            setBorder(titledBorder("Panel 3: Stream Telemetry & MISB KLV Data"));
            setPreferredSize(new Dimension(380, 480));

            JPanel summary = new JPanel(new GridLayout(0, 1, 2, 3));
            summary.setBackground(new Color(14, 20, 28));
            summary.setBorder(new EmptyBorder(6, 8, 6, 8));

            summary.add(kvRow("UAS / Designation:", callsignVal));
            summary.add(kvRow("Mission / Sensor:", missionVal));
            summary.add(kvRow("Precision UTC:", timeVal));
            summary.add(kvRow("Platform Lat/Lon/Alt:", uasPosVal));
            summary.add(kvRow("Hdg / Pitch / Roll / Spd:", uasAttVal));
            summary.add(kvRow("Gimbal Az / El / Roll:", gimbalVal));
            summary.add(kvRow("FOV / Slant Range:", fovRangeVal));
            summary.add(kvRow("Stare Center:", stareVal));
            summary.add(kvRow("Footprint Geometry:", fpSrcVal));
            summary.add(kvRow("ST 0903 VMTI Targets:", vmtiVal));
            summary.add(kvRow("Zenoh RX Counters:", rxStatsVal));

            add(summary, BorderLayout.NORTH);

            klvTableModel = new DefaultTableModel(new Object[]{"MISB KLV Tag", "Decoded Value"}, 0) {
                @Override
                public boolean isCellEditable(int row, int column) {
                    return false;
                }
            };
            JTable table = new JTable(klvTableModel);
            table.setBackground(new Color(11, 16, 23));
            table.setForeground(FG_TEXT);
            table.setGridColor(new Color(30, 41, 59));
            table.setFont(new Font("Monospaced", Font.PLAIN, 11));
            table.setRowHeight(20);
            table.getTableHeader().setBackground(new Color(24, 34, 48));
            table.getTableHeader().setForeground(ACCENT_CYAN);
            table.getTableHeader().setFont(new Font("SansSerif", Font.BOLD, 11));
            table.getColumnModel().getColumn(0).setPreferredWidth(235);
            table.getColumnModel().getColumn(1).setPreferredWidth(185);

            JScrollPane scroll = new JScrollPane(table);
            scroll.getViewport().setBackground(new Color(11, 16, 23));
            scroll.setBorder(BorderFactory.createLineBorder(new Color(45, 58, 76)));
            add(scroll, BorderLayout.CENTER);
        }

        void refreshFromState(String uasId, PerUasViewState st, GoatCastReceiver rx) {
            if (rx != null) {
                rxStatsVal.setText(String.format(Locale.US,
                        "Samples=%d  TS=%d  KLV=%d  %.0fKB",
                        rx.getZenohSamplesReceived(),
                        rx.getTsPacketsReceived(),
                        rx.getKlvFramesDecoded(),
                        rx.getBytesReceived() / 1024.0));
            } else {
                rxStatsVal.setText("Disconnected");
            }

            FmvTelemetry tel = st != null ? st.latestTelemetry : null;
            if (tel == null) {
                callsignVal.setText(uasId != null ? uasId : "--");
                return;
            }

            callsignVal.setText(tel.displayCallsign()
                    + (tel.designation != null ? " (" + tel.designation + ")" : ""));
            missionVal.setText((tel.missionId != null ? tel.missionId : "--")
                    + (tel.sensorName != null ? " / " + tel.sensorName : ""));
            timeVal.setText(UTC_FMT.format(Instant.ofEpochMilli(tel.utcEpochMs)));

            uasPosVal.setText(tel.hasValidOwnshipPosition()
                    ? String.format(Locale.US, "%.5f, %.5f @ %.0fm", tel.sensorLat, tel.sensorLon, tel.effectiveAltM())
                    : "--");
            uasAttVal.setText(String.format(Locale.US, "%.1f deg / %.1f / %.1f / %.0fm/s",
                    nz(tel.headingDeg), nz(tel.pitchDeg), nz(tel.rollDeg), nz(tel.groundSpeedMps)));
            gimbalVal.setText(String.format(Locale.US, "Az %.1f  El %.1f  Rl %.1f deg",
                    nz(tel.relAzDeg), nz(tel.relElDeg), nz(tel.relRollDeg)));
            fovRangeVal.setText(String.format(Locale.US, "%.1fx%.1f deg  |  %.0f m",
                    nz(tel.hfovDeg), nz(tel.vfovDeg), nz(tel.slantRangeM)));
            stareVal.setText(tel.hasValidFrameCenter()
                    ? String.format(Locale.US, "%.5f, %.5f (%.0fm)", tel.centerLat, tel.centerLon, nz(tel.centerElevMslM))
                    : "--");
            fpSrcVal.setText(tel.hasValidFootprintCorners()
                    ? (tel.cornersComputedByRayCast ? "4 Corners (3D Ray-Cast)" : "4 Corners (ST 0601 Tags)")
                    : "None");
            vmtiVal.setText(tel.vmtiTargets.isEmpty() ? "0 targets" : (tel.vmtiTargets.size() + " active"));

            StringBuilder sig = new StringBuilder();
            for (Map.Entry<String, String> e : tel.klvTags.entrySet()) {
                sig.append(e.getKey()).append('=').append(e.getValue()).append(';');
            }
            String s = sig.toString();
            if (!s.equals(lastKlvSig)) {
                lastKlvSig = s;
                klvTableModel.setRowCount(0);
                for (Map.Entry<String, String> e : tel.klvTags.entrySet()) {
                    klvTableModel.addRow(new Object[]{e.getKey(), e.getValue()});
                }
            }
        }

        private static double nz(double v) {
            return Double.isFinite(v) ? v : 0.0;
        }

        private static JLabel valLabel() {
            JLabel l = new JLabel("--");
            l.setForeground(FG_TEXT);
            l.setFont(new Font("Monospaced", Font.PLAIN, 11));
            return l;
        }

        private static JPanel kvRow(String key, JLabel val) {
            JPanel r = new JPanel(new BorderLayout(6, 0));
            r.setOpaque(false);
            JLabel k = new JLabel(key);
            k.setForeground(FG_MUTED);
            k.setFont(new Font("SansSerif", Font.PLAIN, 11));
            k.setPreferredSize(new Dimension(142, 16));
            r.add(k, BorderLayout.WEST);
            r.add(val, BorderLayout.CENTER);
            return r;
        }
    }

    private JButton browseBtn(JTextField target) {
        JButton b = new JButton("...");
        b.setBackground(new Color(30, 41, 59));
        b.setForeground(FG_TEXT);
        b.setFocusPainted(false);
        b.setMargin(new Insets(1, 5, 1, 5));
        b.addActionListener(e -> {
            JFileChooser fc = new JFileChooser(new File("."));
            if (fc.showOpenDialog(frame) == JFileChooser.APPROVE_OPTION) {
                target.setText(fc.getSelectedFile().getPath());
            }
        });
        return b;
    }

    private static TitledBorder titledBorder(String title) {
        TitledBorder tb = BorderFactory.createTitledBorder(
                BorderFactory.createLineBorder(new Color(51, 65, 85)), title);
        tb.setTitleColor(ACCENT_CYAN);
        tb.setTitleFont(new Font("SansSerif", Font.BOLD, 12));
        return tb;
    }

    private static JLabel darkLabel(String text) {
        JLabel l = new JLabel(text);
        l.setForeground(FG_TEXT);
        l.setFont(new Font("SansSerif", Font.PLAIN, 11));
        l.setBorder(new EmptyBorder(0, 0, 0, 3));
        return l;
    }

    private static JTextField darkField(String text, int cols) {
        JTextField f = new JTextField(text, cols);
        f.setCaretPosition(0);
        f.setBackground(new Color(11, 16, 23));
        f.setForeground(FG_TEXT);
        f.setCaretColor(ACCENT_CYAN);
        f.setFont(new Font("Monospaced", Font.PLAIN, 11));
        f.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(new Color(56, 72, 94)),
                new EmptyBorder(2, 5, 2, 5)));
        return f;
    }

    private static JCheckBox darkCheck(String text, boolean selected) {
        JCheckBox cb = new JCheckBox(text, selected);
        cb.setOpaque(false);
        cb.setForeground(FG_TEXT);
        cb.setFont(new Font("SansSerif", Font.PLAIN, 11));
        return cb;
    }

    private static String defaultIfExists(String relPath) {
        if (Files.exists(Paths.get(relPath))) {
            return relPath;
        }
        java.nio.file.Path found = TacticalMapLayerEngine.findExistingAssetPath(relPath);
        return found != null ? found.toString() : "";
    }

    private static boolean hasFlag(String[] args, String flag) {
        if (args == null) return false;
        for (String a : args) {
            if (flag.equalsIgnoreCase(a)) return true;
        }
        return false;
    }

    private static String argValue(String[] args, String key, String def) {
        if (args == null) return def;
        for (int i = 0; i < args.length - 1; i++) {
            if (key.equalsIgnoreCase(args[i])) return args[i + 1];
        }
        return def;
    }
}
