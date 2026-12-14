package io.goatcast.demo;

import io.goatcast.sdk.GoatCastTransmitter;
import io.goatcast.sdk.config.GoatTransmitterConfig;
import io.goatcast.sdk.config.ZenohEndpointConfig;
import io.goatcast.sdk.stanag4609.FmvTelemetry;
import io.goatcast.sdk.stanag4609.Stanag4609SampleGenerator;
import io.goatcast.sdk.stanag4609.Stanag4609TsFileStreamer;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.border.EmptyBorder;
import javax.swing.border.TitledBorder;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.GridLayout;
import java.awt.Insets;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Demo Application 1: Reads a NATO STANAG 4609 {@code .ts} file and publishes its video
 * and MISB ST 0601 / ST 0102 / ST 0903 telemetry to a GOAT Zenoh 1.x router over mTLS
 * using {@link GoatCastTransmitter}.
 *
 * <p>Supports both an interactive Swing GUI (default) and a headless CLI mode ({@code --cli}).</p>
 */
public final class GoatCastTransmitterDemo {

    private static final Color BG_DARK = new Color(15, 23, 34);
    private static final Color PANEL_DARK = new Color(22, 32, 46);
    private static final Color FG_TEXT = new Color(226, 232, 240);
    private static final Color FG_MUTED = new Color(148, 163, 184);
    private static final Color ACCENT_CYAN = new Color(56, 189, 248);
    private static final Color ACCENT_GREEN = new Color(61, 204, 145);
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");

    private JFrame frame;
    private JTextField tsFileField;
    private JTextField endpointField;
    private JTextField rootCaField;
    private JTextField clientCertField;
    private JTextField clientKeyField;
    private JCheckBox verifyHostnameBox;
    private JCheckBox trustServerCertBox;

    private JTextField anchorField;
    private JTextField siteField;
    private JTextField uasOverrideField;
    private JCheckBox loopBox;
    private JComboBox<String> speedCombo;

    private JCheckBox pubPresenceBox;
    private JCheckBox pubCopStateBox;
    private JCheckBox pubTelemetryBox;
    private JCheckBox pubRawKlvBox;
    private JCheckBox pubRawTsBox;
    private JCheckBox pubTsIdrOnlyBox;

    private JButton startStopBtn;
    private JButton genSampleBtn;
    private JButton localRouterBtn;

    private JLabel statusVal;
    private JLabel uasIdVal;
    private JLabel tsAuVal;
    private JLabel idrVal;
    private JLabel klvVal;
    private JLabel stateVal;
    private JLabel bytesVal;
    private JLabel posVal;
    private JTextArea logArea;

    private volatile GoatCastTransmitter transmitter;
    private volatile Thread streamThread;
    private final AtomicBoolean stopSignal = new AtomicBoolean(false);
    private volatile EmbeddedZenohRouter localRouter;
    private volatile String latestUasId = "--";
    private volatile FmvTelemetry latestTelemetry;

    public static void main(String[] args) throws Exception {
        if (hasFlag(args, "--cli")) {
            runCli(args);
            return;
        }
        SwingUtilities.invokeLater(() -> {
            GoatCastTransmitterDemo app = new GoatCastTransmitterDemo();
            app.buildAndShowGui(null, null, true);
        });
    }

    /** Launches the Transmitter Demo GUI, optionally pre-populated and auto-started. */
    public static GoatCastTransmitterDemo launchGui(String initialEndpoint, Path initialTsFile, boolean autoStart) {
        GoatCastTransmitterDemo app = new GoatCastTransmitterDemo();
        app.buildAndShowGui(initialEndpoint, initialTsFile, false);
        if (autoStart) {
            SwingUtilities.invokeLater(app::startStreaming);
        }
        return app;
    }

    public static String resolveDefaultTsPath() {
        if (Files.isRegularFile(Paths.get("data/baltic_recon_demo_short.ts"))) {
            return "data/baltic_recon_demo_short.ts";
        }
        Path found = TacticalMapLayerEngine.findExistingAssetPath("data/baltic_recon_demo_short.ts");
        if (found != null) {
            return found.toString();
        }
        return "samples/reaper11-demo.ts";
    }

    private static void runCli(String[] args) throws Exception {
        String fileArg = argValue(args, "--file", resolveDefaultTsPath());
        String endpoint = argValue(args, "--endpoint", "tls/127.0.0.1:7447");
        String ca = argValue(args, "--ca", defaultIfExists("certs/ca.pem"));
        String cert = argValue(args, "--cert", defaultIfExists("certs/sender.pem"));
        String key = argValue(args, "--key", defaultIfExists("certs/sender.key"));
        String anchor = argValue(args, "--anchor", "usareur-af/g6");
        String site = argValue(args, "--site", "goat-cast");
        String uasOverride = argValue(args, "--uas-id", "");
        boolean trustAll = hasFlag(args, "--trust-server-cert");
        boolean verifyHost = hasFlag(args, "--verify-hostname");
        boolean loop = hasFlag(args, "--loop");
        boolean idrOnly = hasFlag(args, "--idr-only");
        double speed = Double.parseDouble(argValue(args, "--speed", "1.0"));

        Path tsPath = Paths.get(fileArg);
        if (!Files.isRegularFile(tsPath)) {
            System.out.println("[GOAT-Cast TX CLI] Sample .ts not found at " + tsPath + "; generating 10s sample...");
            Stanag4609SampleGenerator.generateOrbitSampleTs(tsPath, "REAPER-11", 10, 15);
        }

        ZenohEndpointConfig zenohCfg = ZenohEndpointConfig.builder()
                .endpoint(endpoint)
                .rootCaCertPath(ca)
                .clientCertPath(cert)
                .clientKeyPath(key)
                .verifyHostname(verifyHost)
                .trustServerCert(trustAll)
                .build();

        GoatTransmitterConfig txCfg = GoatTransmitterConfig.builder()
                .zenoh(zenohCfg)
                .anchor(anchor)
                .site(site)
                .uasIdOverride(uasOverride)
                .publishPresence(true)
                .publishCopState(true)
                .publishVolatileTelemetry(true)
                .publishVolatileRawKlv(true)
                .publishVolatileRawTs(!idrOnly)
                .publishVolatileTsIdr(idrOnly)
                .build();

        AtomicBoolean stop = new AtomicBoolean(false);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> stop.set(true)));

        try (GoatCastTransmitter tx = new GoatCastTransmitter(txCfg)) {
            tx.setLogListener(msg -> System.out.println("[GOAT-Cast TX] " + msg));
            tx.start();
            Stanag4609TsFileStreamer.streamFile(
                    tsPath, tx, null, speed, loop, stop::get,
                    msg -> System.out.println("[GOAT-Cast TX] " + msg));
            System.out.printf(Locale.US,
                    "[GOAT-Cast TX] Completed: sent=%d (TS AUs=%d, IDR=%d, KLV=%d, State=%d, Telemetry=%d, Bytes=%d)%n",
                    tx.getSentCount(), tx.getTsAuSentCount(), tx.getTsIdrSentCount(),
                    tx.getKlvSentCount(), tx.getStateSentCount(), tx.getTelemetrySentCount(), tx.getBytesSent());
        }
    }

    private void buildAndShowGui(String initialEndpoint, Path initialTsFile, boolean standaloneProcess) {
        frame = new JFrame("GOAT-Cast Transmitter Demo (STANAG 4609 -> GOAT Zenoh mTLS)");
        DemoIcons.applyPublisherIcons(frame, standaloneProcess);
        frame.setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
        frame.setSize(880, 830);
        frame.setLocationByPlatform(true);

        JPanel root = new JPanel(new BorderLayout(10, 10));
        root.setBackground(BG_DARK);
        root.setBorder(new EmptyBorder(10, 12, 10, 12));

        JPanel topForms = new JPanel();
        topForms.setLayout(new BoxLayout(topForms, BoxLayout.Y_AXIS));
        topForms.setOpaque(false);

        // Publisher Banner with 32px Publisher Icon
        JPanel banner = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 2));
        banner.setOpaque(false);
        JLabel pubIconLbl = new JLabel(DemoIcons.publisherIcon32());
        JLabel bannerTitle = new JLabel("GOAT-Cast Publisher / Transmitter (STANAG 4609 MPEG-TS -> Zenoh mTLS)");
        bannerTitle.setForeground(ACCENT_CYAN);
        bannerTitle.setFont(new Font("SansSerif", Font.BOLD, 14));
        banner.add(pubIconLbl);
        banner.add(bannerTitle);
        topForms.add(banner);
        topForms.add(Box.createVerticalStrut(6));

        // 1. STANAG 4609 TS File Source Section
        JPanel filePanel = createSectionPanel("1. STANAG 4609 MPEG-TS Source");
        filePanel.setLayout(new GridBagLayout());
        GridBagConstraints gc = baseGbc();

        String defaultTs = initialTsFile != null
                ? initialTsFile.toString()
                : resolveDefaultTsPath();
        tsFileField = darkField(defaultTs, 34);
        JButton browseTsBtn = smallButton("Browse...");
        browseTsBtn.addActionListener(e -> chooseFile(tsFileField));
        genSampleBtn = smallButton("Generate Sample .ts");
        genSampleBtn.setForeground(ACCENT_CYAN);
        genSampleBtn.addActionListener(e -> generateSampleAsync());

        addRow(filePanel, gc, 0, "TS File Path:", tsFileField, browseTsBtn, genSampleBtn);

        JPanel playOpts = new JPanel(new FlowLayout(FlowLayout.LEFT, 12, 0));
        playOpts.setOpaque(false);
        loopBox = darkCheck("Loop File Continuously", true);
        speedCombo = new JComboBox<>(new String[]{"1.0x (Real-Time PTS)", "2.0x Fast", "0.5x Half Speed"});
        playOpts.add(loopBox);
        playOpts.add(darkLabel("Pacing:"));
        playOpts.add(speedCombo);
        addWideRow(filePanel, gc, 1, "Playback:", playOpts);
        topForms.add(filePanel);
        topForms.add(Box.createVerticalStrut(8));

        // 2. Zenoh mTLS Connection Section
        JPanel connPanel = createSectionPanel("2. GOAT Zenoh 1.x mTLS Connection");
        connPanel.setLayout(new GridBagLayout());
        GridBagConstraints cc = baseGbc();

        endpointField = darkField(initialEndpoint != null ? initialEndpoint : "tls/127.0.0.1:7447", 28);
        localRouterBtn = smallButton("Start Local mTLS Test Router (:7447)");
        localRouterBtn.setForeground(ACCENT_GREEN);
        localRouterBtn.addActionListener(e -> toggleLocalMtlsRouter());
        addRow(connPanel, cc, 0, "Zenoh Endpoint:", endpointField, localRouterBtn, null);

        rootCaField = darkField(defaultIfExists("certs/ca.pem"), 34);
        JButton browseCa = smallButton("Browse...");
        browseCa.addActionListener(e -> chooseFile(rootCaField));
        addRow(connPanel, cc, 1, "Root CA (.pem/.p12):", rootCaField, browseCa, null);

        clientCertField = darkField(defaultIfExists("certs/sender.pem"), 34);
        JButton browseCert = smallButton("Browse...");
        browseCert.addActionListener(e -> chooseFile(clientCertField));
        addRow(connPanel, cc, 2, "Client Cert (.pem/.p12):", clientCertField, browseCert, null);

        clientKeyField = darkField(defaultIfExists("certs/sender.key"), 34);
        JButton browseKey = smallButton("Browse...");
        browseKey.addActionListener(e -> chooseFile(clientKeyField));
        addRow(connPanel, cc, 3, "Client Key (.key/.pem):", clientKeyField, browseKey, null);

        JPanel tlsFlags = new JPanel(new FlowLayout(FlowLayout.LEFT, 14, 0));
        tlsFlags.setOpaque(false);
        verifyHostnameBox = darkCheck("Verify Server Hostname", false);
        trustServerCertBox = darkCheck("Trust Any Server Cert (Dev Only)", false);
        tlsFlags.add(verifyHostnameBox);
        tlsFlags.add(trustServerCertBox);
        addWideRow(connPanel, cc, 4, "TLS Verification:", tlsFlags);
        topForms.add(connPanel);
        topForms.add(Box.createVerticalStrut(8));

        // 3. GOAT Topic Lanes Section
        JPanel lanePanel = createSectionPanel("3. GOAT Hierarchical Key-Expression Lanes");
        lanePanel.setLayout(new GridBagLayout());
        GridBagConstraints lc = baseGbc();

        JPanel prefixRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        prefixRow.setOpaque(false);
        anchorField = darkField("usareur-af/g6", 14);
        siteField = darkField("goat-cast", 10);
        uasOverrideField = darkField("", 10);
        prefixRow.add(darkLabel("Anchor:"));
        prefixRow.add(anchorField);
        prefixRow.add(darkLabel("Site:"));
        prefixRow.add(siteField);
        prefixRow.add(darkLabel("UAS ID Override (optional):"));
        prefixRow.add(uasOverrideField);
        addWideRow(lanePanel, lc, 0, "Routing:", prefixRow);

        JPanel checksGrid = new JPanel(new GridLayout(2, 3, 8, 4));
        checksGrid.setOpaque(false);
        pubPresenceBox = darkCheck("Presence (<anchor>/presence/<uas>)", true);
        pubCopStateBox = darkCheck("COP State JSON (5 Hz)", true);
        pubTelemetryBox = darkCheck("Volatile Telemetry JSON (30 Hz)", true);
        pubRawKlvBox = darkCheck("Volatile Raw KLV (30 Hz)", true);
        pubRawTsBox = darkCheck("Full MPEG-TS Video (30 Hz)", true);
        pubTsIdrOnlyBox = darkCheck("Self-Contained IDR Only (~1 Hz)", false);
        pubTsIdrOnlyBox.addActionListener(e -> {
            if (pubTsIdrOnlyBox.isSelected()) pubRawTsBox.setSelected(false);
        });
        pubRawTsBox.addActionListener(e -> {
            if (pubRawTsBox.isSelected()) pubTsIdrOnlyBox.setSelected(false);
        });
        checksGrid.add(pubPresenceBox);
        checksGrid.add(pubCopStateBox);
        checksGrid.add(pubTelemetryBox);
        checksGrid.add(pubRawKlvBox);
        checksGrid.add(pubRawTsBox);
        checksGrid.add(pubTsIdrOnlyBox);
        addWideRow(lanePanel, lc, 1, "Lanes:", checksGrid);
        topForms.add(lanePanel);

        root.add(topForms, BorderLayout.NORTH);

        // 4. Center Controls + Live Metrics + Event Log
        JPanel centerPanel = new JPanel(new BorderLayout(8, 8));
        centerPanel.setOpaque(false);

        JPanel actionAndStats = new JPanel(new BorderLayout(8, 8));
        actionAndStats.setOpaque(false);

        startStopBtn = new JButton("Start Transmitting to GOAT Zenoh");
        startStopBtn.setFont(new Font("SansSerif", Font.BOLD, 13));
        startStopBtn.setBackground(new Color(22, 101, 52));
        startStopBtn.setForeground(Color.WHITE);
        startStopBtn.setFocusPainted(false);
        startStopBtn.setPreferredSize(new Dimension(260, 36));
        startStopBtn.addActionListener(e -> {
            if (transmitter != null) {
                stopStreaming();
            } else {
                startStreaming();
            }
        });
        JPanel btnWrap = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        btnWrap.setOpaque(false);
        btnWrap.add(startStopBtn);
        actionAndStats.add(btnWrap, BorderLayout.NORTH);

        JPanel statsPanel = createSectionPanel("Live Publish Metrics");
        statsPanel.setLayout(new GridLayout(2, 4, 12, 6));
        statusVal = metricLabel("IDLE", FG_MUTED);
        uasIdVal = metricLabel("--", ACCENT_CYAN);
        tsAuVal = metricLabel("0", FG_TEXT);
        idrVal = metricLabel("0", FG_TEXT);
        klvVal = metricLabel("0", FG_TEXT);
        stateVal = metricLabel("0", FG_TEXT);
        bytesVal = metricLabel("0 KB", FG_TEXT);
        posVal = metricLabel("--", FG_TEXT);

        statsPanel.add(metricCell("Session Status", statusVal));
        statsPanel.add(metricCell("Resolved UAS ID", uasIdVal));
        statsPanel.add(metricCell("TS Video AUs Sent", tsAuVal));
        statsPanel.add(metricCell("IDR Keyframes Sent", idrVal));
        statsPanel.add(metricCell("Raw KLV Sent", klvVal));
        statsPanel.add(metricCell("State / Tel JSON", stateVal));
        statsPanel.add(metricCell("Total Payload Sent", bytesVal));
        statsPanel.add(metricCell("UAS Lat / Lon", posVal));
        actionAndStats.add(statsPanel, BorderLayout.CENTER);

        centerPanel.add(actionAndStats, BorderLayout.NORTH);

        logArea = new JTextArea(8, 70);
        logArea.setEditable(false);
        logArea.setBackground(new Color(10, 15, 22));
        logArea.setForeground(new Color(186, 230, 253));
        logArea.setFont(new Font("Monospaced", Font.PLAIN, 12));
        JScrollPane logScroll = new JScrollPane(logArea);
        logScroll.setBorder(titledBorder("Transmitter Log"));
        centerPanel.add(logScroll, BorderLayout.CENTER);

        root.add(centerPanel, BorderLayout.CENTER);
        frame.setContentPane(root);

        Timer uiTimer = new Timer(250, e -> refreshMetricsUi());
        uiTimer.start();

        frame.addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                uiTimer.stop();
                stopStreaming();
                if (localRouter != null) {
                    localRouter.close();
                    localRouter = null;
                }
            }
        });

        appendLog("Ready. Select a STANAG 4609 .ts file (or click 'Generate Sample .ts') and click Start.");
        frame.setVisible(true);
    }

    private void generateSampleAsync() {
        genSampleBtn.setEnabled(false);
        Path target = Paths.get("samples/reaper11-demo.ts");
        appendLog("Generating 12-second STANAG 4609 H.264 + MISB ST 0601/0903 sample at " + target + "...");
        Thread t = new Thread(() -> {
            try {
                Stanag4609SampleGenerator.generateOrbitSampleTs(target, "REAPER-11", 12, 15);
                SwingUtilities.invokeLater(() -> {
                    tsFileField.setText(target.toString());
                    genSampleBtn.setEnabled(true);
                    appendLog("Generated STANAG 4609 sample: " + target.toAbsolutePath());
                });
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> {
                    genSampleBtn.setEnabled(true);
                    appendLog("Sample generation failed: " + ex.getMessage());
                    JOptionPane.showMessageDialog(frame, ex.getMessage(), "Generation Error", JOptionPane.ERROR_MESSAGE);
                });
            }
        }, "sample-ts-gen");
        t.setDaemon(true);
        t.start();
    }

    private void toggleLocalMtlsRouter() {
        if (localRouter != null) {
            localRouter.close();
            localRouter = null;
            localRouterBtn.setText("Start Local mTLS Test Router (:7447)");
            appendLog("Stopped embedded local mTLS test router.");
            return;
        }
        try {
            Path ca = Paths.get(rootCaField.getText().trim().isEmpty() ? "certs/ca.pem" : rootCaField.getText().trim());
            Path srvCert = Paths.get("certs/router.pem");
            Path srvKey = Paths.get("certs/router.key");
            if (!Files.isReadable(ca) || !Files.isReadable(srvCert) || !Files.isReadable(srvKey)) {
                throw new IllegalStateException("Expected test certs in certs/ (ca.pem, router.pem, router.key)");
            }
            localRouter = EmbeddedZenohRouter.startMtls("127.0.0.1", 7447, ca, srvCert, srvKey);
            localRouter.setLogListener(msg -> appendLog("[Local mTLS Router] " + msg));
            endpointField.setText("tls/127.0.0.1:" + localRouter.getPort());
            localRouterBtn.setText("Stop Local mTLS Router (:" + localRouter.getPort() + ")");
            appendLog("Started embedded mTLS Zenoh 1.x router on tls/127.0.0.1:" + localRouter.getPort());
        } catch (Exception ex) {
            appendLog("Could not start local mTLS router: " + ex.getMessage());
            JOptionPane.showMessageDialog(frame, ex.getMessage(), "Router Error", JOptionPane.ERROR_MESSAGE);
        }
    }

    public void startStreaming() {
        if (transmitter != null) return;
        Path tsFile = Paths.get(tsFileField.getText().trim());
        stopSignal.set(false);
        startStopBtn.setText("Stop Transmitting");
        startStopBtn.setBackground(new Color(153, 27, 27));

        double speed = switch (speedCombo.getSelectedIndex()) {
            case 1 -> 2.0;
            case 2 -> 0.5;
            default -> 1.0;
        };
        boolean loop = loopBox.isSelected();

        ZenohEndpointConfig zenohCfg = ZenohEndpointConfig.builder()
                .endpoint(endpointField.getText().trim())
                .rootCaCertPath(rootCaField.getText().trim())
                .clientCertPath(clientCertField.getText().trim())
                .clientKeyPath(clientKeyField.getText().trim())
                .verifyHostname(verifyHostnameBox.isSelected())
                .trustServerCert(trustServerCertBox.isSelected())
                .build();

        GoatTransmitterConfig txCfg = GoatTransmitterConfig.builder()
                .zenoh(zenohCfg)
                .anchor(anchorField.getText().trim())
                .site(siteField.getText().trim())
                .uasIdOverride(uasOverrideField.getText().trim())
                .publishPresence(pubPresenceBox.isSelected())
                .publishCopState(pubCopStateBox.isSelected())
                .publishVolatileTelemetry(pubTelemetryBox.isSelected())
                .publishVolatileRawKlv(pubRawKlvBox.isSelected())
                .publishVolatileRawTs(pubRawTsBox.isSelected())
                .publishVolatileTsIdr(pubTsIdrOnlyBox.isSelected())
                .build();

        GoatCastTransmitter tx = new GoatCastTransmitter(txCfg);
        tx.setLogListener(this::appendLog);
        tx.setTelemetryPublishedListener((uasId, snap) -> {
            latestUasId = uasId;
            latestTelemetry = snap;
        });
        this.transmitter = tx;

        Thread worker = new Thread(() -> {
            try {
                if (!Files.isRegularFile(tsFile)) {
                    appendLog("Sample .ts not found at " + tsFile + "; auto-generating 12s orbit clip...");
                    Stanag4609SampleGenerator.generateOrbitSampleTs(tsFile, "REAPER-11", 12, 15);
                }
                tx.start();
                Stanag4609TsFileStreamer.streamFile(
                        tsFile, tx, null, speed, loop, stopSignal::get, this::appendLog);
                appendLog("Finished streaming " + tsFile.getFileName());
            } catch (Exception ex) {
                appendLog("Streaming stopped with error: " + ex.getMessage());
            } finally {
                tx.close();
                if (this.transmitter == tx) {
                    this.transmitter = null;
                }
                SwingUtilities.invokeLater(() -> {
                    startStopBtn.setText("Start Transmitting to GOAT Zenoh");
                    startStopBtn.setBackground(new Color(22, 101, 52));
                });
            }
        }, "goat-cast-tx-demo-worker");
        worker.setDaemon(true);
        this.streamThread = worker;
        worker.start();
    }

    public void stopStreaming() {
        stopSignal.set(true);
        GoatCastTransmitter tx = this.transmitter;
        this.transmitter = null;
        if (tx != null) {
            tx.close();
        }
        Thread wt = this.streamThread;
        this.streamThread = null;
        if (wt != null) {
            wt.interrupt();
        }
        if (startStopBtn != null) {
            startStopBtn.setText("Start Transmitting to GOAT Zenoh");
            startStopBtn.setBackground(new Color(22, 101, 52));
        }
    }

    private void refreshMetricsUi() {
        GoatCastTransmitter tx = this.transmitter;
        if (tx == null) {
            statusVal.setText("STOPPED");
            statusVal.setForeground(FG_MUTED);
            return;
        }
        boolean up = tx.isConnected();
        statusVal.setText(up ? "PUBLISHING" : "CONNECTING");
        statusVal.setForeground(up ? ACCENT_GREEN : new Color(251, 191, 36));
        uasIdVal.setText(latestUasId);
        tsAuVal.setText(String.valueOf(tx.getTsAuSentCount()));
        idrVal.setText(String.valueOf(tx.getTsIdrSentCount()));
        klvVal.setText(String.valueOf(tx.getKlvSentCount()));
        stateVal.setText(tx.getStateSentCount() + " / " + tx.getTelemetrySentCount());
        bytesVal.setText(String.format(Locale.US, "%.1f KB", tx.getBytesSent() / 1024.0));
        FmvTelemetry snap = latestTelemetry;
        if (snap != null && snap.hasValidOwnshipPosition()) {
            posVal.setText(String.format(Locale.US, "%.4f, %.4f", snap.sensorLat, snap.sensorLon));
        }
    }

    private void appendLog(String msg) {
        String line = "[" + LocalTime.now().format(TIME_FMT) + "] " + msg + "\n";
        SwingUtilities.invokeLater(() -> {
            if (logArea != null) {
                logArea.append(line);
                logArea.setCaretPosition(logArea.getDocument().getLength());
            }
        });
    }

    private void chooseFile(JTextField target) {
        JFileChooser fc = new JFileChooser(new File("."));
        if (fc.showOpenDialog(frame) == JFileChooser.APPROVE_OPTION) {
            target.setText(fc.getSelectedFile().getPath());
        }
    }

    private static JPanel createSectionPanel(String title) {
        JPanel p = new JPanel();
        p.setBackground(PANEL_DARK);
        p.setBorder(BorderFactory.createCompoundBorder(
                titledBorder(title), new EmptyBorder(6, 8, 6, 8)));
        return p;
    }

    private static TitledBorder titledBorder(String title) {
        TitledBorder tb = BorderFactory.createTitledBorder(
                BorderFactory.createLineBorder(new Color(51, 65, 85)), title);
        tb.setTitleColor(ACCENT_CYAN);
        tb.setTitleFont(new Font("SansSerif", Font.BOLD, 12));
        return tb;
    }

    private static GridBagConstraints baseGbc() {
        GridBagConstraints gc = new GridBagConstraints();
        gc.insets = new Insets(3, 4, 3, 4);
        gc.fill = GridBagConstraints.HORIZONTAL;
        gc.anchor = GridBagConstraints.WEST;
        return gc;
    }

    private static void addRow(JPanel p, GridBagConstraints gc, int row, String label,
                               JTextField field, JButton btn1, JButton btn2) {
        gc.gridy = row;
        gc.gridx = 0;
        gc.weightx = 0;
        p.add(darkLabel(label), gc);

        gc.gridx = 1;
        gc.weightx = 1.0;
        p.add(field, gc);

        if (btn1 != null) {
            gc.gridx = 2;
            gc.weightx = 0;
            p.add(btn1, gc);
        }
        if (btn2 != null) {
            gc.gridx = 3;
            gc.weightx = 0;
            p.add(btn2, gc);
        }
    }

    private static void addWideRow(JPanel p, GridBagConstraints gc, int row, String label, JPanel content) {
        gc.gridy = row;
        gc.gridx = 0;
        gc.weightx = 0;
        gc.gridwidth = 1;
        p.add(darkLabel(label), gc);

        gc.gridx = 1;
        gc.weightx = 1.0;
        gc.gridwidth = 3;
        p.add(content, gc);
        gc.gridwidth = 1;
    }

    private static JLabel darkLabel(String text) {
        JLabel l = new JLabel(text);
        l.setForeground(FG_TEXT);
        l.setFont(new Font("SansSerif", Font.PLAIN, 12));
        l.setBorder(new EmptyBorder(0, 0, 0, 4));
        return l;
    }

    private static JTextField darkField(String text, int cols) {
        JTextField f = new JTextField(text, cols);
        f.setCaretPosition(0);
        f.setBackground(new Color(12, 18, 28));
        f.setForeground(FG_TEXT);
        f.setCaretColor(ACCENT_CYAN);
        f.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(new Color(56, 72, 94)),
                new EmptyBorder(3, 6, 3, 6)));
        return f;
    }

    private static JCheckBox darkCheck(String text, boolean selected) {
        JCheckBox cb = new JCheckBox(text, selected);
        cb.setOpaque(false);
        cb.setForeground(FG_TEXT);
        cb.setFont(new Font("SansSerif", Font.PLAIN, 11));
        return cb;
    }

    private static JButton smallButton(String text) {
        JButton b = new JButton(text);
        b.setBackground(new Color(30, 41, 59));
        b.setForeground(FG_TEXT);
        b.setFocusPainted(false);
        b.setFont(new Font("SansSerif", Font.PLAIN, 11));
        return b;
    }

    private static JLabel metricLabel(String initial, Color color) {
        JLabel l = new JLabel(initial);
        l.setForeground(color);
        l.setFont(new Font("Monospaced", Font.BOLD, 13));
        return l;
    }

    private static JPanel metricCell(String title, JLabel valLabel) {
        JPanel cell = new JPanel(new BorderLayout(0, 2));
        cell.setOpaque(false);
        JLabel t = new JLabel(title);
        t.setForeground(FG_MUTED);
        t.setFont(new Font("SansSerif", Font.PLAIN, 10));
        cell.add(t, BorderLayout.NORTH);
        cell.add(valLabel, BorderLayout.CENTER);
        return cell;
    }

    private static String defaultIfExists(String relPath) {
        if (Files.exists(Paths.get(relPath))) {
            return relPath;
        }
        Path found = TacticalMapLayerEngine.findExistingAssetPath(relPath);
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
            if (key.equalsIgnoreCase(args[i])) {
                return args[i + 1];
            }
        }
        return def;
    }
}
