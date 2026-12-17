package rostros.vision;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Pipeline de vision: deteccion (Viola-Jones) -> alineacion -> LBP -> red neuronal.
 * Tambien genera las muestras (con aumento de datos) para el entrenamiento.
 */
public class Reconocedor {
    public static class Deteccion {
        public int x, y, w, h;
        public String nombre = "?";
        public double confianza;
        public int vecinos;
        public float[] caracteristicas;
    }

    private final DetectorHaar detector;
    private volatile Modelo modelo;
    public int maxLadoDeteccion = 640;
    public double tamMinRelativo = 0.06;

    public Reconocedor(File cascada) throws Exception {
        this.detector = new DetectorHaar(cascada);
    }

    public void modelo(Modelo m) { this.modelo = m; }
    public Modelo modelo() { return modelo; }
    public DetectorHaar detector() { return detector; }

    /** Detecta rostros en una imagen; las coordenadas devueltas son de la imagen original. */
    public List<DetectorHaar.Rect> detectar(BufferedImage img) {
        BufferedImage peq = Imagen.limitar(img, maxLadoDeteccion);
        double esc = img.getWidth() / (double) peq.getWidth();
        Imagen.Gris g = Imagen.gris(peq);
        int min = Math.max(24, (int) (Math.min(g.w, g.h) * tamMinRelativo));
        List<DetectorHaar.Rect> rs = detector.detectar(g, min, Math.min(g.w, g.h));
        for (DetectorHaar.Rect r : rs) {
            r.x = (int) Math.round(r.x * esc); r.y = (int) Math.round(r.y * esc);
            r.w = (int) Math.round(r.w * esc); r.h = (int) Math.round(r.h * esc);
        }
        return rs;
    }

    /** Recorte normalizado del rostro (TAM x TAM, ecualizado). */
    public static Imagen.Gris alinear(Imagen.Gris g, double x, double y, double w, double h) {
        double lado = Math.max(w, h);
        Imagen.Gris r = Imagen.recorte(g, x + w / 2.0, y + h / 2.0, lado, LBP.TAM);
        Imagen.ecualizar(r);
        return r;
    }

    /** Detecta e identifica todos los rostros de un cuadro. */
    public List<Deteccion> procesar(BufferedImage img) {
        List<DetectorHaar.Rect> rs = detectar(img);
        List<Deteccion> res = new ArrayList<Deteccion>();
        if (rs.isEmpty()) return res;
        Imagen.Gris g = Imagen.gris(img);
        Modelo m = modelo;
        for (DetectorHaar.Rect r : rs) {
            Deteccion d = new Deteccion();
            d.x = r.x; d.y = r.y; d.w = r.w; d.h = r.h; d.vecinos = r.vecinos;
            d.caracteristicas = LBP.describir(alinear(g, r.x, r.y, r.w, r.h));
            if (m != null) {
                Modelo.Prediccion p = m.identificar(d.caracteristicas);
                d.nombre = p.nombre;
                d.confianza = p.confianza;
            }
            res.add(d);
        }
        return res;
    }

    /**
     * Rostro principal de una foto de entrenamiento. Si el detector no encuentra rostro
     * (p.ej. fotos ya recortadas y pequenas) se reintenta ampliada y, si no, se usa la imagen
     * completa como rostro. Devuelve {x,y,w,h} en coordenadas de la imagen.
     */
    public double[] rostroPrincipal(BufferedImage img) {
        for (int intento = 0; intento < 2; intento++) {
            BufferedImage b = img;
            double esc = 1;
            if (intento == 1) {
                if (Math.max(img.getWidth(), img.getHeight()) > 300) break;
                b = Imagen.escalar(img, img.getWidth() * 2, img.getHeight() * 2);
                esc = 0.5;
            }
            Imagen.Gris g = Imagen.gris(Imagen.limitar(b, maxLadoDeteccion));
            double e2 = b.getWidth() / (double) g.w;
            List<DetectorHaar.Rect> rs = detector.detectar(g, Math.max(24, (int) (Math.min(g.w, g.h) * 0.2)), Math.min(g.w, g.h));
            // La mas grande entre las detecciones confiables (>= 4 vecinos); si no hay ninguna
            // confiable, la mas grande de todas (asi siguen funcionando las fotos ya recortadas).
            DetectorHaar.Rect mejor = null;
            for (DetectorHaar.Rect r : rs) {
                boolean conf = r.vecinos >= 4, mejorConf = mejor != null && mejor.vecinos >= 4;
                if (mejor == null || (conf && !mejorConf) || (conf == mejorConf && r.w > mejor.w)) mejor = r;
            }
            if (mejor != null) {
                double f = e2 * esc;
                return new double[]{mejor.x * f, mejor.y * f, mejor.w * f, mejor.h * f};
            }
        }
        return null;
    }

    /** Muestras de entrenamiento (con aumento de datos) a partir de una foto. */
    public List<float[]> muestras(BufferedImage img, int aumentos, long semilla, boolean[] detectado) {
        double[] r = rostroPrincipal(img);
        detectado[0] = r != null;
        if (r == null) {
            double lado = Math.min(img.getWidth(), img.getHeight()) * 0.8;
            r = new double[]{(img.getWidth() - lado) / 2, (img.getHeight() - lado) / 2, lado, lado};
        }
        Imagen.Gris g = Imagen.gris(img);
        List<float[]> res = new ArrayList<float[]>();
        java.util.Random rnd = new java.util.Random(semilla);
        Imagen.Gris base = alinear(g, r[0], r[1], r[2], r[3]);
        res.add(LBP.describir(base));
        res.add(LBP.describir(Imagen.espejo(base)));
        for (int a = 0; a < aumentos; a++) {
            double s = 1 + (rnd.nextDouble() - 0.5) * 0.16;          // escala +-8%
            double dx = (rnd.nextDouble() - 0.5) * 0.10 * r[2];      // desplazamiento +-5%
            double dy = (rnd.nextDouble() - 0.5) * 0.10 * r[3];
            double w = r[2] * s, h = r[3] * s;
            Imagen.Gris v = alinear(g, r[0] + (r[2] - w) / 2 + dx, r[1] + (r[3] - h) / 2 + dy, w, h);
            res.add(LBP.describir(rnd.nextBoolean() ? Imagen.espejo(v) : v));
        }
        return res;
    }

    /** Dibuja recuadros y nombres sobre una copia del cuadro. */
    public static BufferedImage anotar(BufferedImage img, List<Deteccion> ds) {
        BufferedImage r = new BufferedImage(img.getWidth(), img.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = r.createGraphics();
        g.drawImage(img, 0, 0, null);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        int grosor = Math.max(2, img.getWidth() / 200);
        g.setFont(new Font("SansSerif", Font.BOLD, Math.max(12, img.getWidth() / 40)));
        for (Deteccion d : ds) {
            boolean conocido = !"Desconocido".equals(d.nombre) && !"?".equals(d.nombre);
            Color c = conocido ? new Color(255, 190, 0) : new Color(230, 70, 70);
            g.setColor(c);
            g.setStroke(new BasicStroke(grosor));
            g.drawRect(d.x, d.y, d.w, d.h);
            String t = d.nombre + (d.confianza > 0 ? String.format(" %.0f%%", d.confianza * 100) : "");
            int tw = g.getFontMetrics().stringWidth(t) + 8, th = g.getFontMetrics().getHeight();
            int ty = Math.max(0, d.y - th);
            g.fillRect(d.x, ty, tw, th);
            g.setColor(Color.BLACK);
            g.drawString(t, d.x + 4, ty + th - g.getFontMetrics().getDescent());
        }
        g.dispose();
        return r;
    }
}
