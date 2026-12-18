package dev.zylinderscan;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javax.imageio.ImageIO;

/**
 * CLI: java -cp DIR dev.zylinderscan.AnalyzeZip <scan.zip> [diameterMm] [outputDir]
 * Runs CylinderAnalyzer on an app ZIP, prints the measurement and writes an overlay PNG of the overview frame
 * (projected screw and face circles, axis) next to the ZIP or into outputDir. Exit code 1 when the analysis fails.
 */
public final class AnalyzeZip {
    private AnalyzeZip() {}

    public static void main(String[] args) throws IOException {
        System.setProperty("java.awt.headless", "true");
        if (args.length < 1 || args.length > 3) {
            System.err.println("Aufruf: AnalyzeZip <scan.zip> [Schraubenkopfdurchmesser mm] [Ausgabeordner]");
            System.exit(2);
        }
        Path zip = Path.of(args[0]).toAbsolutePath();
        ScanZipReader.Scan scan = ScanZipReader.read(zip);
        double diameter;
        String source;
        if (args.length >= 2) {
            diameter = Double.parseDouble(args[1].trim().replace(',', '.'));
            source = "Argument";
        } else if (scan.screwDiameterMm() != null) {
            diameter = scan.screwDiameterMm();
            source = "scan.json";
        } else {
            diameter = 9.2;
            source = "Standardwert";
        }
        Path outDir = args.length >= 3 ? Path.of(args[2]) : zip.getParent();
        long withUp = scan.frames().stream().filter(f -> f.up != null).count();
        System.out.printf(Locale.GERMANY, "Scan: %s (%s, %s)%n", zip.getFileName(),
                scan.device() == null ? "Gerät unbekannt" : scan.device(), scan.complete() ? "vollständig" : "unvollständig");
        System.out.printf(Locale.GERMANY, "Bilder: %d, mit Schwerkraftrichtung: %d%n", scan.frames().size(), withUp);
        System.out.printf(Locale.GERMANY, "Schraubenkopf: %.2f mm (%s)%n", diameter, source);
        for (String w : scan.warnings()) System.out.println("Warnung: " + w);
        if (scan.frames().isEmpty()) {
            System.out.println("Keine Bilder im Scan.");
            System.exit(1);
        }

        long t0 = System.nanoTime();
        CylinderAnalyzer.Measurement m = CylinderAnalyzer.analyze(scan.frames(), diameter);
        double seconds = (System.nanoTime() - t0) / 1e9;
        for (String line : describe(m)) System.out.println(line);
        System.out.printf(Locale.GERMANY, "Rechenzeit: %.1f s%n", seconds);
        if (m.diagnostics() != null && !m.diagnostics().isBlank()) {
            System.out.println("Diagnose:");
            for (String line : m.diagnostics().split("\n")) System.out.println("  " + line);
        }

        ScanFrame frame = overviewFrame(scan.frames(), m.overviewFrame());
        List<CylinderAnalyzer.Circle3> circles = new ArrayList<>();
        circles.add(m.screw());
        circles.add(m.leftFace());
        circles.add(m.rightFace());
        String name = zip.getFileName().toString().replaceFirst("\\.zip$", "");
        Path out = outDir.resolve(name + "-overlay.png");
        double[] axisPoint = m.leftFace() != null && m.rightFace() != null
                ? Geo.scale(Geo.add(m.leftFace().center(), m.rightFace().center()), 0.5)
                : m.screw() == null ? null : m.screw().center();
        writeOverlay(frame, circles, axisPoint, m.axis(), describe(m), out);
        System.out.println("Overlay: " + out + " (Bild " + frame.index + ")");
        // 0: sure values, 2: values with doubts, 1: no value.
        System.exit(m.ok() ? 0 : Double.isFinite(m.leftMm()) || Double.isFinite(m.rightMm()) ? 2 : 1);
    }

    static List<String> describe(CylinderAnalyzer.Measurement m) {
        List<String> lines = new ArrayList<>();
        if (!Double.isFinite(m.leftMm()) && !Double.isFinite(m.rightMm())) {
            lines.add("Auswertung fehlgeschlagen: " + m.failure());
            return lines;
        }
        lines.add(String.format(Locale.GERMANY, "Links: %s mm   Rechts: %s mm", tenth(m.leftMm()), tenth(m.rightMm())));
        if (!m.ok()) lines.add("Unsicher: " + m.failure());
        lines.add(String.format(Locale.GERMANY, "ARCore-Maßstab: links %.1f mm, rechts %.1f mm, Faktor %.4f",
                m.arcoreLeftMm(), m.arcoreRightMm(), m.scale()));
        return lines;
    }

    private static String tenth(double mm) {
        return Double.isFinite(mm) ? String.format(Locale.GERMANY, "%.2f", mm) : "–";
    }

    /** The frame with ScanFrame.index == wanted, else list position wanted, else the middle frame. */
    static ScanFrame overviewFrame(List<ScanFrame> frames, int wanted) {
        for (ScanFrame f : frames) if (f.index == wanted) return f;
        if (wanted >= 0 && wanted < frames.size()) return frames.get(wanted);
        return frames.get(frames.size() / 2);
    }

    /** Grey image of the frame in native sensor orientation. */
    static BufferedImage image(ScanFrame f) {
        BufferedImage img = new BufferedImage(f.width, f.height, BufferedImage.TYPE_INT_RGB);
        int[] row = new int[f.width];
        for (int y = 0; y < f.height; y++) {
            for (int x = 0; x < f.width; x++) {
                int g = f.gray[y * f.width + x] & 0xff;
                row[x] = (g << 16) | (g << 8) | g;
            }
            img.setRGB(0, y, f.width, 1, row, 0, f.width);
        }
        return img;
    }

    /** Quarter turns counter-clockwise that bring gravity-up to the top of the image (0 without gravity). */
    static int quarterTurns(ScanFrame f) {
        if (f.up == null) return 0;
        double[] c = Geo.mulT(f.rotation, f.up);
        double right = c[0], down = -c[1];
        if (Math.abs(right) > Math.abs(down)) return right > 0 ? 1 : 3;
        return down > 0 ? 2 : 0;
    }

    /** Rotates by quarter turns counter-clockwise. */
    static BufferedImage rotate(BufferedImage src, int turns) {
        turns = ((turns % 4) + 4) % 4;
        if (turns == 0) return src;
        int w = src.getWidth(), h = src.getHeight();
        boolean swap = turns % 2 == 1;
        BufferedImage dst = new BufferedImage(swap ? h : w, swap ? w : h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < dst.getHeight(); y++) {
            for (int x = 0; x < dst.getWidth(); x++) {
                int sx, sy;
                if (turns == 1) { sx = w - 1 - y; sy = x; }
                else if (turns == 2) { sx = w - 1 - x; sy = h - 1 - y; }
                else { sx = y; sy = h - 1 - x; }
                dst.setRGB(x, y, src.getRGB(sx, sy));
            }
        }
        return dst;
    }

    /** Draws projected circles (null entries skipped; colours red, green, cyan, ...), the axis and text lines. */
    static void writeOverlay(ScanFrame f, List<CylinderAnalyzer.Circle3> circles, double[] axisOrigin, double[] axis,
            List<String> lines, Path out) throws IOException {
        BufferedImage img = image(f);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        float stroke = Math.max(1.5f, f.width / 900f);
        g.setStroke(new BasicStroke(stroke));
        Color[] colors = {Color.RED, Color.GREEN, Color.CYAN, Color.MAGENTA};
        for (int i = 0; i < circles.size(); i++) {
            CylinderAnalyzer.Circle3 c = circles.get(i);
            if (c == null) continue;
            g.setColor(colors[i % colors.length]);
            double[][] e = Geo.basis(c.normal());
            double[] prev = null;
            for (int k = 0; k <= 120; k++) {
                double a = 2 * Math.PI * k / 120;
                double[] p = Geo.add(c.center(), Geo.add(Geo.scale(e[0], c.radius() * Math.cos(a)),
                        Geo.scale(e[1], c.radius() * Math.sin(a))));
                double[] uv = f.project(p);
                if (uv != null && prev != null) g.drawLine((int) Math.round(prev[0]), (int) Math.round(prev[1]),
                        (int) Math.round(uv[0]), (int) Math.round(uv[1]));
                prev = uv;
            }
            double[] uv = f.project(c.center());
            if (uv != null) {
                int u = (int) Math.round(uv[0]), v = (int) Math.round(uv[1]), s = (int) (4 * stroke);
                g.drawLine(u - s, v, u + s, v);
                g.drawLine(u, v - s, u, v + s);
            }
        }
        if (axisOrigin != null && axis != null) {
            double[] a = f.project(Geo.axpy(axisOrigin, -0.08, axis)), b = f.project(Geo.axpy(axisOrigin, 0.08, axis));
            if (a != null && b != null) {
                g.setColor(Color.YELLOW);
                g.drawLine((int) Math.round(a[0]), (int) Math.round(a[1]), (int) Math.round(b[0]), (int) Math.round(b[1]));
            }
        }
        g.dispose();
        img = rotate(img, quarterTurns(f));
        if (lines != null && !lines.isEmpty()) {
            try {
                Graphics2D t = img.createGraphics();
                t.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                int size = Math.max(12, img.getWidth() / 40);
                t.setFont(new Font(Font.SANS_SERIF, Font.BOLD, size));
                t.setColor(new Color(0, 0, 0, 160));
                t.fillRect(0, 0, img.getWidth(), (int) (size * (lines.size() + 0.6)));
                t.setColor(Color.WHITE);
                for (int i = 0; i < lines.size(); i++) t.drawString(lines.get(i), size / 2, (int) (size * (i + 1.1)));
                t.dispose();
            } catch (RuntimeException | Error e) {
                System.err.println("Text nicht gezeichnet: " + e);
            }
        }
        Path parent = out.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        ImageIO.write(img, "png", out.toFile());
    }
}
