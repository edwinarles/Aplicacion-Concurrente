package rostros.vision;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import javax.xml.parsers.DocumentBuilderFactory;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * Detector de rostros Viola-Jones implementado desde cero (sin OpenCV).
 * Lee un clasificador en cascada Haar en formato XML (p.ej. haarcascade_frontalface_default.xml),
 * construye una piramide de escalas, calcula imagenes integrales y evalua la cascada en una
 * ventana deslizante de 24x24. Las detecciones cercanas se agrupan (como groupRectangles).
 */
public class DetectorHaar {
    public static class Rect {
        public int x, y, w, h, vecinos;
        public Rect(int x, int y, int w, int h) { this.x = x; this.y = y; this.w = w; this.h = h; }
        public String toString() { return "[" + x + "," + y + "," + w + "," + h + " v=" + vecinos + "]"; }
    }

    private int ancho, alto;
    private float[] umbralEtapa;
    private int[] inicioEtapa, finEtapa;        // rango de clasificadores debiles por etapa
    private float[] umbralDebil, izq, der;      // por clasificador debil
    private int[] rectIni, rectFin;             // rango de rectangulos por clasificador debil
    private int[] rx, ry, rw, rh;
    private float[] rpeso;

    public double factorEscala = 1.15;
    public int minVecinos = 3;

    public DetectorHaar(File xml) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setExpandEntityReferences(false);
        Document doc = f.newDocumentBuilder().parse(xml);
        Element cascada = (Element) doc.getElementsByTagName("cascade").item(0);
        ancho = Integer.parseInt(texto(hijo(cascada, "width")));
        alto = Integer.parseInt(texto(hijo(cascada, "height")));
        // caracteristicas (rectangulos)
        List<int[]> rects = new ArrayList<int[]>();
        List<Float> pesos = new ArrayList<Float>();
        List<int[]> featRango = new ArrayList<int[]>();
        for (Element feat : items(hijo(cascada, "features"))) {
            int ini = rects.size();
            for (Element r : items(hijo(feat, "rects"))) {
                String[] p = texto(r).trim().split("\\s+");
                rects.add(new int[]{Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2]), Integer.parseInt(p[3])});
                pesos.add(Float.parseFloat(p[4]));
            }
            if (hijo(feat, "tilted") != null && "1".equals(texto(hijo(feat, "tilted")).trim()))
                throw new IllegalArgumentException("caracteristicas inclinadas no soportadas");
            featRango.add(new int[]{ini, rects.size()});
        }
        rx = new int[rects.size()]; ry = new int[rects.size()]; rw = new int[rects.size()]; rh = new int[rects.size()];
        rpeso = new float[rects.size()];
        for (int k = 0; k < rects.size(); k++) {
            int[] r = rects.get(k);
            rx[k] = r[0]; ry[k] = r[1]; rw[k] = r[2]; rh[k] = r[3]; rpeso[k] = pesos.get(k);
        }
        // etapas
        List<Element> etapas = items(hijo(cascada, "stages"));
        umbralEtapa = new float[etapas.size()];
        inicioEtapa = new int[etapas.size()];
        finEtapa = new int[etapas.size()];
        List<float[]> debiles = new ArrayList<float[]>();
        List<Integer> featDe = new ArrayList<Integer>();
        for (int s = 0; s < etapas.size(); s++) {
            Element et = etapas.get(s);
            umbralEtapa[s] = Float.parseFloat(texto(hijo(et, "stageThreshold")).trim());
            inicioEtapa[s] = debiles.size();
            for (Element wc : items(hijo(et, "weakClassifiers"))) {
                String[] n = texto(hijo(wc, "internalNodes")).trim().split("\\s+");
                String[] l = texto(hijo(wc, "leafValues")).trim().split("\\s+");
                if (n.length != 4) throw new IllegalArgumentException("solo se soportan arboles de un nodo (stumps)");
                featDe.add(Integer.parseInt(n[2]));
                debiles.add(new float[]{Float.parseFloat(n[3]), Float.parseFloat(l[0]), Float.parseFloat(l[1])});
            }
            finEtapa[s] = debiles.size();
        }
        int nd = debiles.size();
        umbralDebil = new float[nd]; izq = new float[nd]; der = new float[nd]; rectIni = new int[nd]; rectFin = new int[nd];
        for (int k = 0; k < nd; k++) {
            float[] d = debiles.get(k);
            umbralDebil[k] = d[0]; izq[k] = d[1]; der[k] = d[2];
            int[] rango = featRango.get(featDe.get(k));
            rectIni[k] = rango[0]; rectFin[k] = rango[1];
        }
    }

    // ------------------------------------------------------------ XML
    private static Element hijo(Element e, String nombre) {
        for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling())
            if (n instanceof Element && ((Element) n).getTagName().equals(nombre)) return (Element) n;
        return null;
    }

    private static List<Element> items(Element e) {
        List<Element> r = new ArrayList<Element>();
        NodeList l = e.getChildNodes();
        for (int k = 0; k < l.getLength(); k++)
            if (l.item(k) instanceof Element && ((Element) l.item(k)).getTagName().equals("_")) r.add((Element) l.item(k));
        return r;
    }

    private static String texto(Element e) { return e.getTextContent(); }

    public int etapas() { return umbralEtapa.length; }

    // ------------------------------------------------------------ deteccion
    /** Detecta rostros. minTam/maxTam en pixeles de la imagen original. */
    public List<Rect> detectar(Imagen.Gris g, int minTam, int maxTam) {
        List<Rect> crudos = new ArrayList<Rect>();
        double s = Math.max(1.0, minTam / (double) ancho);
        while (ancho * s <= Math.min(g.w, g.h) && ancho * s <= maxTam) {
            int ws = (int) Math.round(g.w / s), hs = (int) Math.round(g.h / s);
            Imagen.Gris p = s == 1.0 ? g : Imagen.escalar(g, ws, hs);
            escanear(p, s, crudos);
            s *= factorEscala;
        }
        return agrupar(crudos, minVecinos, 0.2);
    }

    private void escanear(Imagen.Gris g, double escala, List<Rect> salida) {
        int w = g.w, h = g.h, W = w + 1;
        int[] ii = new int[(w + 1) * (h + 1)];
        double[] sq = new double[(w + 1) * (h + 1)];
        for (int y = 0; y < h; y++) {
            int fila = 0;
            double filaSq = 0;
            for (int x = 0; x < w; x++) {
                int v = Math.round(g.p[y * w + x]);
                fila += v;
                filaSq += (double) v * v;
                ii[(y + 1) * W + x + 1] = ii[y * W + x + 1] + fila;
                sq[(y + 1) * W + x + 1] = sq[y * W + x + 1] + filaSq;
            }
        }
        int paso = escala > 2 ? 1 : 2;
        double area = (ancho - 2) * (alto - 2);
        for (int y = 0; y + alto <= h; y += paso) {
            for (int x = 0; x + ancho <= w; x += paso) {
                // normalizacion por varianza en el rectangulo interior (1,1,w-2,h-2)
                int a = (y + 1) * W + x + 1, b = (y + 1) * W + x + ancho - 1, c = (y + alto - 1) * W + x + 1, d = (y + alto - 1) * W + x + ancho - 1;
                double suma = ii[d] - ii[b] - ii[c] + ii[a];
                double sumaSq = sq[d] - sq[b] - sq[c] + sq[a];
                double nf = area * sumaSq - suma * suma;
                nf = nf > 0 ? Math.sqrt(nf) : 1;
                if (evaluar(ii, W, x, y, nf)) {
                    salida.add(new Rect((int) Math.round(x * escala), (int) Math.round(y * escala),
                            (int) Math.round(ancho * escala), (int) Math.round(alto * escala)));
                }
            }
        }
    }

    private boolean evaluar(int[] ii, int W, int x, int y, double nf) {
        for (int s = 0; s < umbralEtapa.length; s++) {
            double suma = 0;
            for (int k = inicioEtapa[s]; k < finEtapa[s]; k++) {
                double val = 0;
                for (int r = rectIni[k]; r < rectFin[k]; r++) {
                    int x0 = x + rx[r], y0 = y + ry[r], x1 = x0 + rw[r], y1 = y0 + rh[r];
                    val += rpeso[r] * (ii[y1 * W + x1] - ii[y0 * W + x1] - ii[y1 * W + x0] + ii[y0 * W + x0]);
                }
                suma += val < umbralDebil[k] * nf ? izq[k] : der[k];
            }
            if (suma < umbralEtapa[s]) return false;
        }
        return true;
    }

    /** Agrupamiento de rectangulos similares (equivalente a cv::groupRectangles). */
    static List<Rect> agrupar(List<Rect> rs, int minVecinos, double eps) {
        int n = rs.size();
        int[] padre = new int[n];
        for (int k = 0; k < n; k++) padre[k] = k;
        for (int i = 0; i < n; i++)
            for (int j = i + 1; j < n; j++)
                if (similares(rs.get(i), rs.get(j), eps)) {
                    int a = raiz(padre, i), b = raiz(padre, j);
                    if (a != b) padre[a] = b;
                }
        java.util.Map<Integer, double[]> grupos = new java.util.HashMap<Integer, double[]>();
        for (int k = 0; k < n; k++) {
            int r = raiz(padre, k);
            double[] g = grupos.get(r);
            if (g == null) { g = new double[5]; grupos.put(r, g); }
            Rect x = rs.get(k);
            g[0] += x.x; g[1] += x.y; g[2] += x.w; g[3] += x.h; g[4]++;
        }
        List<Rect> res = new ArrayList<Rect>();
        for (double[] g : grupos.values()) {
            if (g[4] <= minVecinos) continue;
            Rect r = new Rect((int) Math.round(g[0] / g[4]), (int) Math.round(g[1] / g[4]), (int) Math.round(g[2] / g[4]), (int) Math.round(g[3] / g[4]));
            r.vecinos = (int) g[4];
            res.add(r);
        }
        // eliminar rectangulos contenidos en otros mas fuertes
        List<Rect> fin = new ArrayList<Rect>();
        for (Rect a : res) {
            boolean dentro = false;
            for (Rect b : res) {
                if (a == b) continue;
                int dx = (int) (b.w * eps), dy = (int) (b.h * eps);
                if (a.x >= b.x - dx && a.y >= b.y - dy && a.x + a.w <= b.x + b.w + dx && a.y + a.h <= b.y + b.h + dy
                        && (b.vecinos > Math.max(3, a.vecinos) || a.vecinos < 3) && b.w >= a.w) { dentro = true; break; }
            }
            if (!dentro) fin.add(a);
        }
        return fin;
    }

    private static int raiz(int[] p, int k) {
        while (p[k] != k) { p[k] = p[p[k]]; k = p[k]; }
        return k;
    }

    private static boolean similares(Rect a, Rect b, double eps) {
        double delta = eps * (Math.min(a.w, b.w) + Math.min(a.h, b.h)) * 0.5;
        return Math.abs(a.x - b.x) <= delta && Math.abs(a.y - b.y) <= delta
                && Math.abs(a.x + a.w - b.x - b.w) <= delta && Math.abs(a.y + a.h - b.y - b.h) <= delta;
    }
}
