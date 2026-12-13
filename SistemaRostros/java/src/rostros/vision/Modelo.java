package rostros.vision;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Random;

/**
 * Red neuronal (perceptron multicapa) para identificar personas a partir del descriptor LBP:
 *   entrada (d) -> estandarizacion -> oculta (h, ReLU, dropout) -> salida (k, softmax)
 * Implementada desde cero: propagacion hacia adelante, retropropagacion y SGD con momentum.
 * Los pesos se pueden aplanar a float[] para promediarlos entre trabajadores (entrenamiento
 * distribuido por promedio de modelos) y serializar a bytes para su persistencia.
 */
public class Modelo {
    public int d, h, k;
    public float[] media, desv;           // estandarizacion de la entrada
    public float[] w1, b1, w2, b2;
    public String[] etiquetas;
    public float umbral = 0.55f;          // por debajo -> "Desconocido"
    public int version = 0;
    public long fecha;
    public double precision = -1;          // exactitud en validacion

    public Modelo(int d, int h, String[] etiquetas, long semilla) {
        this.d = d; this.h = h; this.k = etiquetas.length; this.etiquetas = etiquetas;
        media = new float[d]; desv = new float[d];
        java.util.Arrays.fill(desv, 1f);
        w1 = new float[h * d]; b1 = new float[h]; w2 = new float[k * h]; b2 = new float[k];
        Random r = new Random(semilla);
        double s1 = Math.sqrt(2.0 / d), s2 = Math.sqrt(1.0 / h);
        for (int i = 0; i < w1.length; i++) w1[i] = (float) (r.nextGaussian() * s1);
        for (int i = 0; i < w2.length; i++) w2[i] = (float) (r.nextGaussian() * s2);
    }

    private Modelo() {}

    // ------------------------------------------------------------ inferencia
    public float[] normalizar(float[] x) {
        float[] z = new float[d];
        for (int i = 0; i < d; i++) z[i] = (x[i] - media[i]) / desv[i];
        return z;
    }

    /** Probabilidades por clase. */
    public double[] predecir(float[] x) {
        float[] z = normalizar(x);
        float[] a = new float[h];
        for (int j = 0; j < h; j++) {
            double s = b1[j];
            int o = j * d;
            for (int i = 0; i < d; i++) s += w1[o + i] * z[i];
            a[j] = s > 0 ? (float) s : 0f;
        }
        return softmax(salida(a));
    }

    private double[] salida(float[] a) {
        double[] o = new double[k];
        for (int c = 0; c < k; c++) {
            double s = b2[c];
            int off = c * h;
            for (int j = 0; j < h; j++) s += w2[off + j] * a[j];
            o[c] = s;
        }
        return o;
    }

    static double[] softmax(double[] o) {
        double max = Double.NEGATIVE_INFINITY;
        for (double v : o) max = Math.max(max, v);
        double s = 0;
        double[] p = new double[o.length];
        for (int c = 0; c < o.length; c++) { p[c] = Math.exp(o[c] - max); s += p[c]; }
        for (int c = 0; c < o.length; c++) p[c] /= s;
        return p;
    }

    public static class Prediccion {
        public final String nombre; public final double confianza; public final int clase;
        Prediccion(String n, double c, int k) { nombre = n; confianza = c; clase = k; }
    }

    public Prediccion identificar(float[] x) {
        double[] p = predecir(x);
        int mejor = 0;
        for (int c = 1; c < k; c++) if (p[c] > p[mejor]) mejor = c;
        return new Prediccion(p[mejor] >= umbral ? etiquetas[mejor] : "Desconocido", p[mejor], mejor);
    }

    // ------------------------------------------------------------ entrenamiento
    /** Calcula media y desviacion de las caracteristicas (se hace una vez, en el coordinador). */
    public void ajustarNormalizacion(float[][] X) {
        double[] m = new double[d], v = new double[d];
        for (float[] x : X) for (int i = 0; i < d; i++) m[i] += x[i];
        for (int i = 0; i < d; i++) m[i] /= X.length;
        for (float[] x : X) for (int i = 0; i < d; i++) { double t = x[i] - m[i]; v[i] += t * t; }
        for (int i = 0; i < d; i++) {
            media[i] = (float) m[i];
            desv[i] = (float) Math.max(1e-3, Math.sqrt(v[i] / X.length));
        }
    }

    /**
     * Una epoca de SGD con momentum sobre (X,y). Devuelve la perdida media (entropia cruzada).
     * Es lo que ejecuta cada trabajador sobre su particion de datos.
     */
    public double entrenarEpoca(float[][] X, int[] y, double lr, int lote, double l2, double dropout, long semilla) {
        int n = X.length;
        if (n == 0) return 0;
        Random r = new Random(semilla);
        int[] orden = new int[n];
        for (int i = 0; i < n; i++) orden[i] = i;
        for (int i = n - 1; i > 0; i--) { int j = r.nextInt(i + 1); int t = orden[i]; orden[i] = orden[j]; orden[j] = t; }
        float[] gw1 = new float[w1.length], gb1 = new float[h], gw2 = new float[w2.length], gb2 = new float[k];
        float[] vw1 = new float[w1.length], vb1 = new float[h], vw2 = new float[w2.length], vb2 = new float[k];
        float[] a = new float[h], da = new float[h];
        boolean[] activa = new boolean[h];
        double perdida = 0;
        double mom = 0.9;
        for (int ini = 0; ini < n; ini += lote) {
            int fin = Math.min(n, ini + lote);
            java.util.Arrays.fill(gw1, 0); java.util.Arrays.fill(gb1, 0); java.util.Arrays.fill(gw2, 0); java.util.Arrays.fill(gb2, 0);
            for (int q = ini; q < fin; q++) {
                int idx = orden[q];
                float[] z = normalizar(X[idx]);
                double esc = 1.0 / (1.0 - dropout);
                for (int j = 0; j < h; j++) {
                    activa[j] = r.nextDouble() >= dropout;
                    if (!activa[j]) { a[j] = 0; continue; }
                    double s = b1[j];
                    int o = j * d;
                    for (int i = 0; i < d; i++) s += w1[o + i] * z[i];
                    a[j] = s > 0 ? (float) (s * esc) : 0f;
                }
                double[] p = softmax(salida(a));
                perdida -= Math.log(Math.max(1e-12, p[y[idx]]));
                java.util.Arrays.fill(da, 0);
                for (int c = 0; c < k; c++) {
                    float dz = (float) (p[c] - (c == y[idx] ? 1 : 0));
                    gb2[c] += dz;
                    int off = c * h;
                    for (int j = 0; j < h; j++) { gw2[off + j] += dz * a[j]; da[j] += dz * w2[off + j]; }
                }
                for (int j = 0; j < h; j++) {
                    if (!activa[j] || a[j] <= 0) continue;
                    float g = (float) (da[j] * esc);
                    gb1[j] += g;
                    int o = j * d;
                    for (int i = 0; i < d; i++) gw1[o + i] += g * z[i];
                }
            }
            float m = fin - ini;
            actualizar(w1, gw1, vw1, lr, mom, l2, m);
            actualizar(b1, gb1, vb1, lr, mom, 0, m);
            actualizar(w2, gw2, vw2, lr, mom, l2, m);
            actualizar(b2, gb2, vb2, lr, mom, 0, m);
        }
        return perdida / n;
    }

    private static void actualizar(float[] w, float[] g, float[] v, double lr, double mom, double l2, float m) {
        for (int i = 0; i < w.length; i++) {
            v[i] = (float) (mom * v[i] - lr * (g[i] / m + l2 * w[i]));
            w[i] += v[i];
        }
    }

    // ------------------------------------------------------------ pesos planos (para promediar)
    public int totalPesos() { return w1.length + b1.length + w2.length + b2.length; }

    public float[] pesos() {
        float[] p = new float[totalPesos()];
        int o = 0;
        for (float[] a : new float[][]{w1, b1, w2, b2}) { System.arraycopy(a, 0, p, o, a.length); o += a.length; }
        return p;
    }

    public void fijarPesos(float[] p) {
        int o = 0;
        for (float[] a : new float[][]{w1, b1, w2, b2}) { System.arraycopy(p, o, a, 0, a.length); o += a.length; }
    }

    public static byte[] aBytes(float[] p) {
        ByteBuffer b = ByteBuffer.allocate(p.length * 4);
        b.asFloatBuffer().put(p);
        return b.array();
    }

    public static float[] deBytes(byte[] b) {
        float[] p = new float[b.length / 4];
        ByteBuffer.wrap(b).asFloatBuffer().get(p);
        return p;
    }

    // ------------------------------------------------------------ persistencia
    public byte[] serializar() {
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            DataOutputStream o = new DataOutputStream(bo);
            o.writeInt(0x524F5354); // "ROST"
            o.writeInt(1);
            o.writeInt(d); o.writeInt(h); o.writeInt(k);
            o.writeInt(version); o.writeLong(fecha); o.writeFloat(umbral); o.writeDouble(precision);
            for (String e : etiquetas) o.writeUTF(e);
            for (float[] a : new float[][]{media, desv, w1, b1, w2, b2}) for (float v : a) o.writeFloat(v);
            o.close();
            return bo.toByteArray();
        } catch (IOException e) { throw new RuntimeException(e); }
    }

    public static Modelo deserializar(byte[] b) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(b));
        if (in.readInt() != 0x524F5354) throw new IOException("archivo de modelo invalido");
        in.readInt();
        Modelo m = new Modelo();
        m.d = in.readInt(); m.h = in.readInt(); m.k = in.readInt();
        m.version = in.readInt(); m.fecha = in.readLong(); m.umbral = in.readFloat(); m.precision = in.readDouble();
        m.etiquetas = new String[m.k];
        for (int c = 0; c < m.k; c++) m.etiquetas[c] = in.readUTF();
        m.media = new float[m.d]; m.desv = new float[m.d];
        m.w1 = new float[m.h * m.d]; m.b1 = new float[m.h]; m.w2 = new float[m.k * m.h]; m.b2 = new float[m.k];
        for (float[] a : new float[][]{m.media, m.desv, m.w1, m.b1, m.w2, m.b2}) for (int i = 0; i < a.length; i++) a[i] = in.readFloat();
        return m;
    }
}
