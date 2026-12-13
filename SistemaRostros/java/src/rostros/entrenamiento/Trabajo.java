package rostros.entrenamiento;

import java.awt.image.BufferedImage;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import rostros.comun.Json;
import rostros.comun.Util;
import rostros.vision.Imagen;
import rostros.vision.Modelo;
import rostros.vision.Reconocedor;

/**
 * Trabajo de un trabajador de entrenamiento sobre SU particion de datos.
 * Atiende los mismos mensajes tanto en modo local (hilo) como remoto (socket):
 *   EXTRAER {fotos:[{y,b64,val}], aumentos, semilla} -> EXTRAIDO {n, detectados, fotos, suma, suma2, val:[{y,x}]}
 *   NORMA   {media, desv}                             -> OK
 *   EPOCA   {pesos, d,h,k, lr, lote, l2, dropout, semilla} -> PESOS {pesos, n, perdida}
 * Los vectores float viajan como base64 (4 bytes por valor).
 */
public class Trabajo {
    private final Reconocedor rec;
    private final int hilos;
    private float[][] X = new float[0][];
    private int[] y = new int[0];
    private float[] media, desv;

    public Trabajo(File cascada, int hilos) throws Exception {
        this.rec = new Reconocedor(cascada);
        this.hilos = Math.max(1, hilos);
    }

    public Map<String, Object> atender(Map<String, Object> m) throws Exception {
        String t = Json.s(m, "t");
        if ("EXTRAER".equals(t)) return extraer(m);
        if ("NORMA".equals(t)) {
            media = Modelo.deBytes(Util.deB64(Json.s(m, "media")));
            desv = Modelo.deBytes(Util.deB64(Json.s(m, "desv")));
            return Json.m("t", "OK");
        }
        if ("EPOCA".equals(t)) return epoca(m);
        return Json.m("t", "ERR", "msg", "desconocido " + t);
    }

    private Map<String, Object> extraer(Map<String, Object> m) throws Exception {
        long t0 = System.currentTimeMillis();
        final int aumentos = Json.i(m, "aumentos");
        final long semilla = Json.l(m, "semilla");
        List<Object> fotos = Json.lista(m, "fotos");
        ExecutorService pool = Executors.newFixedThreadPool(hilos);
        List<Future<Object[]>> fs = new ArrayList<Future<Object[]>>();
        for (int k = 0; k < fotos.size(); k++) {
            final Map<String, Object> f = Json.mapa(fotos.get(k));
            final long s = semilla + k;
            fs.add(pool.submit(() -> {
                BufferedImage img = Imagen.leer(Util.deB64(Json.s(f, "b64")));
                boolean[] det = new boolean[1];
                boolean val = Json.b(f, "val");
                List<float[]> xs = rec.muestras(img, val ? 0 : aumentos, s, det);
                if (val) xs = xs.subList(0, 1);
                return new Object[]{Json.i(f, "y"), xs, det[0], val};
            }));
        }
        List<float[]> nx = new ArrayList<float[]>();
        List<Integer> ny = new ArrayList<Integer>();
        List<Object> valid = new ArrayList<Object>();
        int detectados = 0, errores = 0;
        for (Future<Object[]> f : fs) {
            Object[] r;
            try { r = f.get(); } catch (Exception e) { errores++; continue; }
            if ((Boolean) r[2]) detectados++;
            @SuppressWarnings("unchecked") List<float[]> xs = (List<float[]>) r[1];
            if ((Boolean) r[3]) {
                valid.add(Json.m("y", r[0], "x", Util.b64(Modelo.aBytes(xs.get(0)))));
            } else {
                for (float[] x : xs) { nx.add(x); ny.add((Integer) r[0]); }
            }
        }
        pool.shutdown();
        X = nx.toArray(new float[0][]);
        y = new int[ny.size()];
        for (int k = 0; k < y.length; k++) y[k] = ny.get(k);
        int d = X.length > 0 ? X[0].length : 0;
        float[] suma = new float[d], suma2 = new float[d];
        for (float[] x : X) for (int i = 0; i < d; i++) { suma[i] += x[i]; suma2[i] += x[i] * x[i]; }
        return Json.m("t", "EXTRAIDO", "n", X.length, "d", d, "fotos", fotos.size(), "detectados", detectados,
                "errores", errores, "suma", Util.b64(Modelo.aBytes(suma)), "suma2", Util.b64(Modelo.aBytes(suma2)),
                "val", valid, "ms", System.currentTimeMillis() - t0);
    }

    private Map<String, Object> epoca(Map<String, Object> m) {
        long t0 = System.currentTimeMillis();
        String[] et = new String[Json.i(m, "k")];
        for (int k = 0; k < et.length; k++) et[k] = "c" + k;
        Modelo mod = new Modelo(Json.i(m, "d"), Json.i(m, "h"), et, 0);
        mod.media = media;
        mod.desv = desv;
        mod.fijarPesos(Modelo.deBytes(Util.deB64(Json.s(m, "pesos"))));
        double perdida = mod.entrenarEpoca(X, y, Json.d(m, "lr"), Json.i(m, "lote"), Json.d(m, "l2"), Json.d(m, "dropout"), Json.l(m, "semilla"));
        return Json.m("t", "PESOS", "pesos", Util.b64(Modelo.aBytes(mod.pesos())), "n", X.length, "perdida", perdida,
                "ms", System.currentTimeMillis() - t0);
    }
}
