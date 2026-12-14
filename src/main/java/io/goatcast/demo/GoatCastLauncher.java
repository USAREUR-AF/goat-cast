package io.goatcast.demo;

import io.goatcast.sdk.stanag4609.Stanag4609SampleGenerator;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Font;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;

/**
 * Entry-point launcher for {@code goat-cast-1.0.0-all.jar}.
 *
 * <ul>
 *   <li>{@code java -jar goat-cast-1.0.0-all.jar tx [options]}: Launches {@link GoatCastTransmitterDemo}</li>
 *   <li>{@code java -jar goat-cast-1.0.0-all.jar rx [options]}: Launches {@link GoatCastReceiverDemo}</li>
 *   <li>{@code java -jar goat-cast-1.0.0-all.jar generate-sample [out.ts]}: Generates a synthetic STANAG 4609 {@code .ts} file</li>
 *   <li>{@code java -jar goat-cast-1.0.0-all.jar} (no args): Opens an interactive launcher window</li>
 * </ul>
 */
public final class GoatCastLauncher {

    private GoatCastLauncher() {}

    public static void main(String[] args) throws Exception {
        if (args != null && args.length > 0) {
            String cmd = args[0].trim().toLowerCase();
            String[] tail = Arrays.copyOfRange(args, 1, args.length);
            switch (cmd) {
                case "tx", "--tx", "transmitter", "sender" -> {
                    GoatCastTransmitterDemo.main(tail);
                    return;
                }
                case "rx", "--rx", "receiver" -> {
                    GoatCastReceiverDemo.main(tail);
                    return;
                }
                case "generate-sample", "--generate-sample" -> {
                    Path out = Paths.get(tail.length > 0 ? tail[0] : "samples/reaper11-demo.ts");
                    System.out.println("[GOAT-Cast] Generating synthetic STANAG 4609 .ts at " + out + "...");
                    Stanag4609SampleGenerator.generateOrbitSampleTs(out, "REAPER-11", 12, 15);
                    System.out.println("[GOAT-Cast] Created " + out.toAbsolutePath());
                    return;
                }
                case "loopback", "--loopback" -> {
                    SwingUtilities.invokeLater(GoatCastLauncher::launchOneClickLoopbackDemo);
                    return;
                }
            }
        }
        SwingUtilities.invokeLater(GoatCastLauncher::showLauncherWindow);
    }

    private static void showLauncherWindow() {
        JFrame f = new JFrame("GOAT-Cast Demo Suite");
        DemoIcons.applySuiteIcons(f);
        f.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        f.setSize(520, 360);
        f.setLocationRelativeTo(null);

        JPanel root = new JPanel();
        root.setLayout(new BoxLayout(root, BoxLayout.Y_AXIS));
        root.setBackground(new Color(15, 23, 34));
        root.setBorder(new EmptyBorder(16, 22, 18, 22));

        JLabel suiteLogo = new JLabel(DemoIcons.suiteIcon(48));
        suiteLogo.setAlignmentX(Component.CENTER_ALIGNMENT);

        JLabel title = new JLabel("GOAT-Cast (Pure-Java STANAG 4609 over Zenoh mTLS)");
        title.setForeground(new Color(56, 189, 248));
        title.setFont(new Font("SansSerif", Font.BOLD, 15));
        title.setBorder(new EmptyBorder(0, 4, 0, 4));
        title.setAlignmentX(Component.CENTER_ALIGNMENT);

        JLabel sub = new JLabel("Select a developer reference demo to launch:", javax.swing.SwingConstants.CENTER);
        sub.setForeground(new Color(148, 163, 184));
        sub.setFont(new Font("SansSerif", Font.PLAIN, 12));
        sub.setMaximumSize(new Dimension(460, 24));
        sub.setAlignmentX(Component.CENTER_ALIGNMENT);

        JButton txBtn = launcherBtn("1. Open Transmitter Demo (.ts -> GOAT Zenoh mTLS)",
                new Color(30, 58, 138), DemoIcons.publisherIcon32());
        txBtn.addActionListener(e -> GoatCastTransmitterDemo.launchGui(null, null, false));

        JButton rxBtn = launcherBtn("2. Open 3-Panel Receiver Demo (Video + Map + Telemetry)",
                new Color(30, 58, 138), DemoIcons.subscriberIcon32());
        rxBtn.addActionListener(e -> GoatCastReceiverDemo.launchGui(null, false));

        JButton bothBtn = launcherBtn("3. 1-Click Local mTLS Loopback Demo (Router + RX + TX)",
                new Color(22, 101, 52), null);
        bothBtn.addActionListener(e -> launchOneClickLoopbackDemo());

        root.add(suiteLogo);
        root.add(Box.createVerticalStrut(8));
        root.add(title);
        root.add(Box.createVerticalStrut(6));
        root.add(sub);
        root.add(Box.createVerticalStrut(18));
        root.add(txBtn);
        root.add(Box.createVerticalStrut(10));
        root.add(rxBtn);
        root.add(Box.createVerticalStrut(10));
        root.add(bothBtn);

        f.setContentPane(root);
        f.setVisible(true);
    }

    private static void launchOneClickLoopbackDemo() {
        Thread bootstrap = new Thread(() -> {
            try {
                Path defaultTs = Paths.get(GoatCastTransmitterDemo.resolveDefaultTsPath());
                if (!Files.isRegularFile(defaultTs)) {
                    Stanag4609SampleGenerator.generateOrbitSampleTs(defaultTs, "REAPER-11", 12, 15);
                }
                EmbeddedZenohRouter router;
                Path ca = TacticalMapLayerEngine.findExistingAssetPath("certs/ca.pem");
                Path rCert = TacticalMapLayerEngine.findExistingAssetPath("certs/router.pem");
                Path rKey = TacticalMapLayerEngine.findExistingAssetPath("certs/router.key");
                if (ca != null && rCert != null && rKey != null) {
                    router = EmbeddedZenohRouter.startMtls("127.0.0.1", 0, ca, rCert, rKey);
                } else {
                    router = EmbeddedZenohRouter.startTcp("127.0.0.1", 0);
                }
                String endpoint = router.getConnectEndpoint("127.0.0.1");
                SwingUtilities.invokeLater(() -> {
                    GoatCastReceiverDemo.launchGui(endpoint, true);
                    TimerStartHelper.afterMs(450, () -> GoatCastTransmitterDemo.launchGui(endpoint, defaultTs, true));
                });
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(
                        null, ex.getMessage(), "Loopback Demo Error", JOptionPane.ERROR_MESSAGE));
            }
        }, "loopback-demo-bootstrap");
        bootstrap.setDaemon(true);
        bootstrap.start();
    }

    private static final class TimerStartHelper {
        static void afterMs(int ms, Runnable r) {
            javax.swing.Timer t = new javax.swing.Timer(ms, e -> r.run());
            t.setRepeats(false);
            t.start();
        }
    }

    private static JButton launcherBtn(String label, Color bg, javax.swing.Icon icon) {
        JButton b = new JButton(label, icon);
        b.setIconTextGap(10);
        b.setAlignmentX(Component.CENTER_ALIGNMENT);
        b.setMaximumSize(new Dimension(450, 44));
        b.setPreferredSize(new Dimension(450, 44));
        b.setBackground(bg);
        b.setForeground(Color.WHITE);
        b.setFocusPainted(false);
        b.setFont(new Font("SansSerif", Font.BOLD, 12));
        b.setBorder(BorderFactory.createLineBorder(new Color(71, 85, 105)));
        return b;
    }
}
