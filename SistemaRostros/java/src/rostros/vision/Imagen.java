package rostros.vision;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.Iterator;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.MemoryCacheImageOutputStream;

import rostros.comun.Util;

/** Operaciones de imagen con la libreria estandar (java.awt / javax.imageio). */
public final class Imagen {
    private Imagen() {}

    /** Imagen en escala de grises, valores 0..255. */
    public static class Gris {
        public final int w, h;
        public final float[] p;
        public Gris(int w, int h) { this.w = w; this.h = h; this.p = new float[w * h]; }
        public float at(int x, int y) { return p[y * w + x]; }
    }

    // ------------------------------------------------------------ lectura / escritura
    public static BufferedImage leer(File f) throws IOException {
        String n = f.getName().toLowerCase();
        if (n.endsWith(".pgm")) return leerPgm(Util.leerArchivo(f));
        BufferedImage b = ImageIO.read(f);
        if (b == null) throw new IOException("formato no soportado: " + f);
        return b;
    }

    public static BufferedImage leer(byte[] datos) throws IOException {
        if (datos.length > 2 && datos[0] == 'P' && (datos[1] == '5' || datos[1] == '2')) return leerPgm(datos);
        BufferedImage b = ImageIO.read(new ByteArrayInputStream(datos));
        if (b == null) throw new IOException("imagen invalida");
        return b;
    }

    /** Lector de PGM (P5 binario y P2 texto), formato del dataset AT&T/ORL. */
    public static BufferedImage leerPgm(byte[] d) throws IOException {
        int[] pos = {2};
        boolean binario = d[1] == '5';
        int w = token(d, pos), h = token(d, pos), max = token(d, pos);
        pos[0]++; // un espacio tras maxval
        BufferedImage b = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                int v;
                if (binario) {
                    if (max < 256) v = d[pos[0]++] & 0xff;
                    else { v = ((d[pos[0]] & 0xff) << 8) | (d[pos[0] + 1] & 0xff); pos[0] += 2; }
                } else { pos[0]--; v = token(d, pos); }
                v = v * 255 / max;
                b.setRGB(x, y, (v << 16) | (v << 8) | v);
            }
        return b;
    }

    private static int token(byte[] d, int[] pos) throws IOException {
        int i = pos[0];
        while (i < d.length) {
            if (d[i] == '#') { while (i < d.length && d[i] != '\n') i++; }
            else if (Character.isWhitespace(d[i])) i++;
            else break;
        }
        int v = 0, ini = i;
        while (i < d.length && d[i] >= '0' && d[i] <= '9') v = v * 10 + (d[i++] - '0');
        if (i == ini) throw new IOException("PGM invalido");
        pos[0] = i;
        return v;
    }

    public static byte[] jpeg(BufferedImage img, float calidad) {
        try {
            BufferedImage rgb = img;
            if (img.getType() != BufferedImage.TYPE_INT_RGB) {
                rgb = new BufferedImage(img.getWidth(), img.getHeight(), BufferedImage.TYPE_INT_RGB);
                Graphics2D g = rgb.createGraphics();
                g.drawImage(img, 0, 0, null);
                g.dispose();
            }
            Iterator<ImageWriter> it = ImageIO.getImageWritersByFormatName("jpeg");
            ImageWriter wr = it.next();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            MemoryCacheImageOutputStream out = new MemoryCacheImageOutputStream(bo);
            wr.setOutput(out);
            ImageWriteParam p = wr.getDefaultWriteParam();
            p.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            p.setCompressionQuality(calidad);
            wr.write(null, new IIOImage(rgb, null, null), p);
            out.close();
            wr.dispose();
            return bo.toByteArray();
        } catch (IOException e) { throw new RuntimeException(e); }
    }

    // ------------------------------------------------------------ conversiones
    public static Gris gris(BufferedImage b) {
        int w = b.getWidth(), h = b.getHeight();
        Gris g = new Gris(w, h);
        int[] fila = new int[w];
        for (int y = 0; y < h; y++) {
            b.getRGB(0, y, w, 1, fila, 0, w);
            for (int x = 0; x < w; x++) {
                int c = fila[x];
                g.p[y * w + x] = 0.299f * ((c >> 16) & 0xff) + 0.587f * ((c >> 8) & 0xff) + 0.114f * (c & 0xff);
            }
        }
        return g;
    }

    public static BufferedImage escalar(BufferedImage b, int w, int h) {
        BufferedImage r = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = r.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(b, 0, 0, w, h, null);
        g.dispose();
        return r;
    }

    /** Escala para que el lado mayor sea como maximo 'max' pixeles. */
    /** Gira la imagen 0, 90, 180 o 270 grados en sentido horario (otros valores se redondean a 90). */
    public static BufferedImage rotar(BufferedImage b, int grados) {
        int g = ((Math.round(grados / 90f) * 90) % 360 + 360) % 360;
        if (g == 0) return b;
        int w = b.getWidth(), h = b.getHeight();
        BufferedImage r = new BufferedImage(g == 180 ? w : h, g == 180 ? h : w, BufferedImage.TYPE_INT_RGB);
        AffineTransform t = new AffineTransform();
        if (g == 90) t.translate(h, 0);
        else if (g == 180) t.translate(w, h);
        else t.translate(0, w);
        t.rotate(Math.toRadians(g));
        Graphics2D g2 = r.createGraphics();
        g2.drawImage(b, t, null);
        g2.dispose();
        return r;
    }

    public static BufferedImage limitar(BufferedImage b, int max) {
        int m = Math.max(b.getWidth(), b.getHeight());
        if (m <= max) return b;
        double s = max / (double) m;
        return escalar(b, (int) Math.round(b.getWidth() * s), (int) Math.round(b.getHeight() * s));
    }

    /** Remuestreo bilineal en escala de grises. */
    public static Gris escalar(Gris g, int w, int h) {
        Gris r = new Gris(w, h);
        double sx = g.w / (double) w, sy = g.h / (double) h;
        for (int y = 0; y < h; y++) {
            double fy = (y + 0.5) * sy - 0.5;
            int y0 = Math.max(0, Math.min(g.h - 1, (int) Math.floor(fy)));
            int y1 = Math.min(g.h - 1, y0 + 1);
            double dy = Math.max(0, Math.min(1, fy - y0));
            for (int x = 0; x < w; x++) {
                double fx = (x + 0.5) * sx - 0.5;
                int x0 = Math.max(0, Math.min(g.w - 1, (int) Math.floor(fx)));
                int x1 = Math.min(g.w - 1, x0 + 1);
                double dx = Math.max(0, Math.min(1, fx - x0));
                double v = (1 - dy) * ((1 - dx) * g.at(x0, y0) + dx * g.at(x1, y0)) + dy * ((1 - dx) * g.at(x0, y1) + dx * g.at(x1, y1));
                r.p[y * w + x] = (float) v;
            }
        }
        return r;
    }

    /** Recorte (con relleno por replicacion de borde) y escalado a tam x tam. */
    public static Gris recorte(Gris g, double cx, double cy, double lado, int tam) {
        Gris r = new Gris(tam, tam);
        double s = lado / tam;
        for (int y = 0; y < tam; y++) {
            for (int x = 0; x < tam; x++) {
                double fx = cx - lado / 2 + (x + 0.5) * s, fy = cy - lado / 2 + (y + 0.5) * s;
                int x0 = (int) Math.floor(fx), y0 = (int) Math.floor(fy);
                double dx = fx - x0, dy = fy - y0;
                float a = px(g, x0, y0), b = px(g, x0 + 1, y0), c = px(g, x0, y0 + 1), d = px(g, x0 + 1, y0 + 1);
                r.p[y * tam + x] = (float) ((1 - dy) * ((1 - dx) * a + dx * b) + dy * ((1 - dx) * c + dx * d));
            }
        }
        return r;
    }

    private static float px(Gris g, int x, int y) {
        x = Math.max(0, Math.min(g.w - 1, x));
        y = Math.max(0, Math.min(g.h - 1, y));
        return g.p[y * g.w + x];
    }

    /** Ecualizacion de histograma (normaliza iluminacion). */
    public static void ecualizar(Gris g) {
        int[] hist = new int[256];
        for (float v : g.p) hist[Math.max(0, Math.min(255, (int) v))]++;
        int[] cdf = new int[256];
        int acc = 0, min = -1;
        for (int k = 0; k < 256; k++) { acc += hist[k]; cdf[k] = acc; if (min < 0 && hist[k] > 0) min = acc; }
        int n = g.p.length;
        if (n == min) return;
        for (int k = 0; k < n; k++) {
            int v = Math.max(0, Math.min(255, (int) g.p[k]));
            g.p[k] = 255f * (cdf[v] - min) / (n - min);
        }
    }

    public static Gris espejo(Gris g) {
        Gris r = new Gris(g.w, g.h);
        for (int y = 0; y < g.h; y++) for (int x = 0; x < g.w; x++) r.p[y * g.w + x] = g.p[y * g.w + (g.w - 1 - x)];
        return r;
    }

    public static BufferedImage aImagen(Gris g) {
        BufferedImage b = new BufferedImage(g.w, g.h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < g.h; y++)
            for (int x = 0; x < g.w; x++) {
                int v = Math.max(0, Math.min(255, Math.round(g.p[y * g.w + x])));
                b.setRGB(x, y, (v << 16) | (v << 8) | v);
            }
        return b;
    }

    public static BufferedImage recorteColor(BufferedImage b, int x, int y, int w, int h) {
        x = Math.max(0, x); y = Math.max(0, y);
        w = Math.min(w, b.getWidth() - x); h = Math.min(h, b.getHeight() - y);
        BufferedImage r = new BufferedImage(Math.max(1, w), Math.max(1, h), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = r.createGraphics();
        g.drawImage(b, 0, 0, w, h, x, y, x + w, y + h, null);
        g.dispose();
        return r;
    }
}
