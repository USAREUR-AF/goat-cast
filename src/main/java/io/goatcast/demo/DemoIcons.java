package io.goatcast.demo;

import javax.imageio.ImageIO;
import javax.swing.ImageIcon;
import java.awt.Graphics2D;
import java.awt.Image;
import java.awt.RenderingHints;
import java.awt.Taskbar;
import java.awt.Window;
import java.awt.image.BufferedImage;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * Loads and applies size-matched application icons from {@code img/} (both bundled
 * inside the JAR at {@code /img/*.png} and on disk under {@code img/*.png}):
 * <ul>
 *   <li><b>Publisher / Transmitter</b>: {@code icon_pub_32px.png}, {@code icon_pub_96px.png},
 *       and {@code icon_pub_200px.png} (plus a smooth 16x16 downscale for standard-DPI title bars).</li>
 *   <li><b>Subscriber / Receiver</b>: {@code icon_sub_32px.png}, {@code icon_sub_96px.png},
 *       and {@code icon_sub_200px.png} (plus a smooth 16x16 downscale for standard-DPI title bars).</li>
 *   <li><b>Demo Suite Launcher</b>: {@code icon.png} ({@code 200x200}) with multi-size mipmaps.</li>
 * </ul>
 */
public final class DemoIcons {

    private DemoIcons() {}

    /** Applies the multi-resolution {@code icon_pub_*} icon set to a Transmitter / Publisher window. */
    public static void applyPublisherIcons(Window window, boolean setTaskbarIcon) {
        List<Image> icons = loadRoleIconSet("pub");
        applyToWindow(window, icons, setTaskbarIcon);
    }

    /** Applies the multi-resolution {@code icon_sub_*} icon set to a Receiver / Subscriber window. */
    public static void applySubscriberIcons(Window window, boolean setTaskbarIcon) {
        List<Image> icons = loadRoleIconSet("sub");
        applyToWindow(window, icons, setTaskbarIcon);
    }

    /** Applies {@code icon.png} (with 16/32/96/200px sizes) to the Launcher window. */
    public static void applySuiteIcons(Window window) {
        BufferedImage base = loadPng("icon.png");
        if (base == null) return;
        List<Image> icons = new ArrayList<>(4);
        icons.add(scaleSmooth(base, 16, 16));
        icons.add(scaleSmooth(base, 32, 32));
        icons.add(scaleSmooth(base, 96, 96));
        icons.add(base);
        applyToWindow(window, icons, true);
    }

    /** Returns the native {@code 32x32} Publisher icon ({@code icon_pub_32px.png}) for UI headers/buttons. */
    public static ImageIcon publisherIcon32() {
        BufferedImage img = loadPng("icon_pub_32px.png");
        return img != null ? new ImageIcon(img) : null;
    }

    /** Returns the native {@code 32x32} Subscriber icon ({@code icon_sub_32px.png}) for UI headers/buttons. */
    public static ImageIcon subscriberIcon32() {
        BufferedImage img = loadPng("icon_sub_32px.png");
        return img != null ? new ImageIcon(img) : null;
    }

    /** Returns {@code icon.png} scaled cleanly to {@code sizePx x sizePx} for the Launcher header. */
    public static ImageIcon suiteIcon(int sizePx) {
        BufferedImage img = loadPng("icon.png");
        if (img == null) return null;
        return new ImageIcon(scaleSmooth(img, sizePx, sizePx));
    }

    public static List<Image> loadRoleIconSet(String role) {
        BufferedImage px32 = loadPng("icon_" + role + "_32px.png");
        BufferedImage px96 = loadPng("icon_" + role + "_96px.png");
        BufferedImage px200 = loadPng("icon_" + role + "_200px.png");

        List<Image> icons = new ArrayList<>(4);
        if (px32 != null) {
            icons.add(scaleSmooth(px32, 16, 16)); // 100%-DPI Windows titlebar slot
            icons.add(px32);                      // 32x32 taskbar & 200%-DPI titlebar slot
        }
        if (px96 != null) {
            icons.add(px96);                      // 96x96 Alt+Tab & HiDPI taskbar slot
        }
        if (px200 != null) {
            icons.add(px200);                     // 200x200 Dock / large switcher slot
        }
        return icons;
    }

    static BufferedImage loadPng(String fileName) {
        try (InputStream in = DemoIcons.class.getResourceAsStream("/img/" + fileName)) {
            if (in != null) {
                BufferedImage img = ImageIO.read(in);
                if (img != null) return img;
            }
        } catch (Exception ignored) {}

        Path diskPath = Paths.get("img", fileName);
        if (Files.isReadable(diskPath)) {
            try {
                return ImageIO.read(diskPath.toFile());
            } catch (Exception ignored) {}
        }
        return null;
    }

    private static void applyToWindow(Window window, List<Image> icons, boolean setTaskbarIcon) {
        if (window == null || icons == null || icons.isEmpty()) return;
        window.setIconImages(icons);
        if (setTaskbarIcon && Taskbar.isTaskbarSupported()) {
            try {
                Taskbar tb = Taskbar.getTaskbar();
                if (tb.isSupported(Taskbar.Feature.ICON_IMAGE)) {
                    // Highest-resolution image (200x200) is last in list
                    tb.setIconImage(icons.get(icons.size() - 1));
                }
            } catch (Exception ignored) {}
        }
    }

    private static BufferedImage scaleSmooth(BufferedImage src, int targetW, int targetH) {
        if (src.getWidth() == targetW && src.getHeight() == targetH) {
            return src;
        }
        BufferedImage dst = new BufferedImage(targetW, targetH, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g2 = dst.createGraphics();
        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.drawImage(src, 0, 0, targetW, targetH, null);
        g2.dispose();
        return dst;
    }
}
