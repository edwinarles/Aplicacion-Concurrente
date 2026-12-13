package rostros.vision;

/**
 * Descriptor de textura LBP (Local Binary Patterns) uniforme, por celdas.
 * Rostro alineado de TAM x TAM -> grilla de CELDAS x CELDAS -> histograma de 59 patrones por celda.
 * Cada histograma se normaliza (L1) y se le aplica raiz (Hellinger); el vector final es unitario.
 */
public final class LBP {
    public static final int TAM = 64, CELDAS = 8, BINS = 59;
    public static final int DIM = CELDAS * CELDAS * BINS;
    private static final int[] UNIFORME = new int[256];

    static {
        int etiqueta = 0;
        for (int k = 0; k < 256; k++) {
            int transiciones = 0;
            for (int b = 0; b < 8; b++) {
                int a = (k >> b) & 1, c = (k >> ((b + 1) % 8)) & 1;
                if (a != c) transiciones++;
            }
            UNIFORME[k] = transiciones <= 2 ? etiqueta++ : -1;
        }
        for (int k = 0; k < 256; k++) if (UNIFORME[k] < 0) UNIFORME[k] = 58; // patrones no uniformes
    }

    private LBP() {}

    public static float[] describir(Imagen.Gris g) {
        if (g.w != TAM || g.h != TAM) g = Imagen.escalar(g, TAM, TAM);
        float[] h = new float[DIM];
        int celda = TAM / CELDAS;
        int[] dx = {-1, 0, 1, 1, 1, 0, -1, -1}, dy = {-1, -1, -1, 0, 1, 1, 1, 0};
        for (int y = 0; y < TAM; y++) {
            for (int x = 0; x < TAM; x++) {
                float c = g.p[y * TAM + x];
                int cod = 0;
                for (int b = 0; b < 8; b++) {
                    int xx = Math.max(0, Math.min(TAM - 1, x + dx[b])), yy = Math.max(0, Math.min(TAM - 1, y + dy[b]));
                    if (g.p[yy * TAM + xx] >= c) cod |= 1 << b;
                }
                int ci = Math.min(CELDAS - 1, y / celda) * CELDAS + Math.min(CELDAS - 1, x / celda);
                h[ci * BINS + UNIFORME[cod]]++;
            }
        }
        float porCelda = celda * celda;
        for (int k = 0; k < DIM; k++) h[k] = (float) Math.sqrt(h[k] / porCelda);
        float inv = (float) (1.0 / Math.sqrt(CELDAS * CELDAS));
        for (int k = 0; k < DIM; k++) h[k] *= inv;
        return h;
    }
}
