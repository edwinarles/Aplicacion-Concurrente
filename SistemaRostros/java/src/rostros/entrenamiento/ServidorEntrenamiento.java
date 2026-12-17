package rostros.entrenamiento;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.locks.ReentrantLock;

import rostros.comun.Conexion;
import rostros.comun.Json;
import rostros.comun.Util;
import rostros.vision.Modelo;

/**
 * Servidor de entrenamiento (coordinador).
 *
 * - Lee el dataset (datos/dataset/<Persona>/*.jpg|png|pgm|bmp) y entrena la red neuronal.
 * - Modos: secuencial (1 hilo), paralelo (P hilos locales) o distribuido (trabajadores
 *   remotos conectados por socket, cada uno con su particion de fotos). En cada epoca cada
 *   trabajador entrena sobre su particion y el coordinador promedia los pesos (ponderado).
 * - Persiste cada version del modelo en modelos/ y la sirve a los servidores de testeo.
 * - Permite agregar personas nuevas (AGREGAR_PERSONA) y re-entrenar.
 *
 * Protocolo (JSON por linea sobre TCP):
 *   trabajador -> HOLA {nombre, hilos}       luego atiende EXTRAER / NORMA / EPOCA
 *   cliente    -> MODELO_INFO | MODELO_GET | AGREGAR_PERSONA {nombre, imagenes[]} | ENTRENAR | ESTADO
 */
public class ServidorEntrenamiento {
    interface Ejecutor {
        Map<String, Object> pedir(Map<String, Object> m) throws Exception;
        String nombre();
    }

    static class Local implements Ejecutor {
        final Trabajo t; final String n;
        Local(File cascada, int hilos, String n) throws Exception { t = new Trabajo(cascada, hilos); this.n = n; }
        public Map<String, Object> pedir(Map<String, Object> m) throws Exception { return t.atender(m); }
        public String nombre() { return n; }
    }

    static class Remoto implements Ejecutor {
        final Conexion con; final String n; final int hilos;
        Remoto(Conexion con, String n, int hilos) { this.con = con; this.n = n; this.hilos = hilos; }
        public synchronized Map<String, Object> pedir(Map<String, Object> m) throws Exception {
            Map<String, Object> r = con.pedir(m);
            if ("ERR".equals(Json.s(r, "t"))) throw new IOException(Json.s(r, "msg"));
            return r;
        }
        public String nombre() { return n + "@" + con.remoto(); }
    }

    // configuracion
    File dataset = new File("datos/dataset"), modelos = new File("modelos"), cascada = new File("modelos/haarcascade_frontalface_default.xml");
    int puerto = 5000, hilos = 4, epocas = 30, ocultas = 128, aumentos = 4, minTrabajadores = 1, locales = 0, lote = 32;
    String modo = "paralelo";
    double lr = 0.02, l2 = 1e-4, dropout = 0.3;
    float umbral = 0.55f;

    final List<Remoto> remotos = new CopyOnWriteArrayList<Remoto>();
    volatile Modelo actual;
    volatile byte[] actualBytes;
    final ReentrantLock entrenando = new ReentrantLock();
    volatile Map<String, Object> ultimo = new LinkedHashMap<String, Object>();
    volatile String fase = "inactivo";

    // ------------------------------------------------------------ dataset
    static final String[] EXT = {".jpg", ".jpeg", ".png", ".pgm", ".bmp", ".gif"};

    static boolean esImagen(File f) {
        String n = f.getName().toLowerCase();
        for (String e : EXT) if (n.endsWith(e)) return true;
        return false;
    }

    List<File> personas() {
        List<File> r = new ArrayList<File>();
        File[] ds = dataset.listFiles();
        if (ds == null) return r;
        for (File d : ds) if (d.isDirectory()) r.add(d);
        Collections.sort(r);
        return r;
    }

    // ------------------------------------------------------------ entrenamiento
    public Modelo entrenar() throws Exception {
        if (!entrenando.tryLock()) throw new IllegalStateException("ya hay un entrenamiento en curso");
        try { return entrenarInterno(); } finally { entrenando.unlock(); fase = "inactivo"; }
    }

    private Modelo entrenarInterno() throws Exception {
        long t0 = System.currentTimeMillis();
        fase = "leyendo dataset";
        List<File> ps = personas();
        if (ps.size() < 2) throw new IllegalStateException("se necesitan al menos 2 personas en " + dataset.getAbsolutePath());
        String[] etiquetas = new String[ps.size()];
        List<Map<String, Object>> fotos = new ArrayList<Map<String, Object>>();
        int nVal = 0;
        for (int c = 0; c < ps.size(); c++) {
            etiquetas[c] = ps.get(c).getName();
            File[] fs = ps.get(c).listFiles();
            if (fs == null) continue;
            Arrays.sort(fs);
            int j = 0;
            for (File f : fs) {
                if (!esImagen(f)) continue;
                boolean val = fs.length >= 4 && j % 5 == 4;
                if (val) nVal++;
                fotos.add(Json.m("y", c, "b64", Util.b64(Util.leerArchivo(f)), "val", val, "_c", c));
                j++;
            }
        }
        Util.log("[entrenamiento] %d personas, %d fotos (%d de validacion), modo=%s", etiquetas.length, fotos.size(), nVal, modo);

        // ejecutores segun el modo
        List<Ejecutor> ej = new ArrayList<Ejecutor>();
        if (modo.equals("secuencial")) ej.add(new Local(cascada, 1, "local-0"));
        else if (modo.equals("paralelo")) for (int k = 0; k < hilos; k++) ej.add(new Local(cascada, 1, "hilo-" + k));
        else {
            fase = "esperando trabajadores";
            long limite = System.currentTimeMillis() + 300000;
            while (remotos.size() < minTrabajadores && System.currentTimeMillis() < limite) {
                Util.log("[entrenamiento] esperando trabajadores remotos: %d/%d conectados", remotos.size(), minTrabajadores);
                Util.dormir(3000);
            }
            ej.addAll(remotos);
            for (int k = 0; k < locales; k++) ej.add(new Local(cascada, 1, "local-" + k));
            if (ej.isEmpty()) throw new IllegalStateException("no hay trabajadores disponibles");
        }
        List<String> nombres = new ArrayList<String>();
        for (Ejecutor e : ej) nombres.add(e.nombre());
        Util.log("[entrenamiento] trabajadores: %s", nombres);

        // particion estratificada (round-robin por persona) de las fotos
        List<List<Object>> particiones = new ArrayList<List<Object>>();
        for (int k = 0; k < ej.size(); k++) particiones.add(new ArrayList<Object>());
        for (int k = 0; k < fotos.size(); k++) particiones.get(k % ej.size()).add(fotos.get(k));

        // fase 1: extraccion de caracteristicas distribuida
        fase = "extrayendo caracteristicas";
        long tE = System.currentTimeMillis();
        List<Map<String, Object>> extr = paralelo(ej, particiones, new Pedido() {
            public Map<String, Object> mensaje(int k) {
                return Json.m("t", "EXTRAER", "fotos", particiones.get(k), "aumentos", aumentos, "semilla", 1000L * k);
            }
        });
        int d = 0;
        long n = 0;
        int detectados = 0, totalFotos = 0;
        double[] suma = null, suma2 = null;
        List<float[]> vx = new ArrayList<float[]>();
        List<Integer> vy = new ArrayList<Integer>();
        for (Map<String, Object> r : extr) {
            // Una particion puede quedar solo con fotos de validacion (p.ej. con 20 hilos, las fotos 4 y 9
            // de cada persona caen siempre en los mismos trabajadores): no aporta muestras de
            // entrenamiento (d = 0), pero sus fotos y sus muestras de validacion si cuentan.
            detectados += Json.i(r, "detectados");
            totalFotos += Json.i(r, "fotos");
            int dr = Json.i(r, "d");
            if (dr > 0) {
                d = dr;
                if (suma == null) { suma = new double[d]; suma2 = new double[d]; }
                float[] s1 = Modelo.deBytes(Util.deB64(Json.s(r, "suma"))), s2 = Modelo.deBytes(Util.deB64(Json.s(r, "suma2")));
                for (int i = 0; i < d; i++) { suma[i] += s1[i]; suma2[i] += s2[i]; }
                n += Json.l(r, "n");
            }
            for (Object o : Json.lista(r, "val")) {
                Map<String, Object> v = Json.mapa(o);
                vx.add(Modelo.deBytes(Util.deB64(Json.s(v, "x"))));
                vy.add(Json.i(v, "y"));
            }
        }
        if (n == 0) throw new IllegalStateException("no se extrajeron muestras");
        long msExtr = System.currentTimeMillis() - tE;
        Util.log("[entrenamiento] extraccion: %d muestras (con aumento), rostro detectado en %d/%d fotos, %d ms", n, detectados, totalFotos, msExtr);

        Modelo m = new Modelo(d, ocultas, etiquetas, 42);
        m.umbral = umbral;
        for (int i = 0; i < d; i++) {
            double mu = suma[i] / n;
            m.media[i] = (float) mu;
            m.desv[i] = (float) Math.max(1e-3, Math.sqrt(Math.max(0, suma2[i] / n - mu * mu)));
        }
        final Map<String, Object> norma = Json.m("t", "NORMA", "media", Util.b64(Modelo.aBytes(m.media)), "desv", Util.b64(Modelo.aBytes(m.desv)));
        paralelo(ej, particiones, new Pedido() { public Map<String, Object> mensaje(int k) { return norma; } });

        // fase 2: epocas con promedio de pesos
        fase = "entrenando";
        long tT = System.currentTimeMillis();
        double precision = -1, perdida = 0;
        List<Object> historial = new ArrayList<Object>();
        for (int e = 1; e <= epocas; e++) {
            final double lrE = e <= epocas * 0.7 ? lr : lr * 0.3;
            final String pesos = Util.b64(Modelo.aBytes(m.pesos()));
            final int ep = e;
            final int dd = d, kk = etiquetas.length;
            List<Map<String, Object>> rs = paralelo(ej, particiones, new Pedido() {
                public Map<String, Object> mensaje(int k) {
                    return Json.m("t", "EPOCA", "pesos", pesos, "d", dd, "h", ocultas, "k", kk, "lr", lrE, "lote", lote,
                            "l2", l2, "dropout", dropout, "semilla", ep * 7919L + k);
                }
            });
            float[] prom = new float[m.totalPesos()];
            long total = 0;
            perdida = 0;
            for (Map<String, Object> r : rs) {
                long nr = Json.l(r, "n");
                if (nr == 0) continue;
                float[] p = Modelo.deBytes(Util.deB64(Json.s(r, "pesos")));
                for (int i = 0; i < prom.length; i++) prom[i] += p[i] * nr;
                total += nr;
                perdida += Json.d(r, "perdida") * nr;
            }
            for (int i = 0; i < prom.length; i++) prom[i] /= total;
            perdida /= total;
            m.fijarPesos(prom);
            precision = evaluar(m, vx, vy);
            historial.add(Json.m("epoca", e, "perdida", perdida, "precision", precision));
            fase = "entrenando epoca " + e + "/" + epocas;
            Util.log("[entrenamiento] epoca %2d/%d  perdida=%.4f  precision_validacion=%s  (%d trabajadores)", e, epocas, perdida,
                    precision < 0 ? "-" : String.format("%.1f%%", precision * 100), ej.size());
        }
        long msEnt = System.currentTimeMillis() - tT;

        // persistencia del modelo
        m.version = (actual == null ? ultimaVersion() : actual.version) + 1;
        m.fecha = System.currentTimeMillis();
        m.precision = precision;
        publicar(m, true);
        long ms = System.currentTimeMillis() - t0;
        Map<String, Object> u = new LinkedHashMap<String, Object>();
        u.put("version", m.version);
        u.put("modo", modo);
        u.put("trabajadores", nombres);
        u.put("personas", etiquetas.length);
        u.put("fotos", totalFotos);
        u.put("muestras", n);
        u.put("rostros_detectados", detectados);
        u.put("precision_validacion", precision);
        u.put("ms_extraccion", msExtr);
        u.put("ms_entrenamiento", msEnt);
        u.put("ms_total", ms);
        u.put("epocas", epocas);
        u.put("fecha", Util.fecha(m.fecha));
        u.put("historial", historial);
        ultimo = u;
        Map<String, Object> resumen = new LinkedHashMap<String, Object>(u);
        resumen.remove("historial");
        try {
            java.io.FileOutputStream fo = new java.io.FileOutputStream(new File(modelos, "historial.jsonl"), true);
            fo.write((Json.str(resumen) + "\n").getBytes(Util.UTF8));
            fo.close();
        } catch (IOException e) { Util.log("no se pudo escribir historial: %s", e.getMessage()); }
        Util.log("[entrenamiento] MODELO v%d listo: %d personas, precision=%.1f%%, tiempo total %.1f s (extraccion %.1f s, entrenamiento %.1f s)",
                m.version, etiquetas.length, precision * 100, ms / 1000.0, msExtr / 1000.0, msEnt / 1000.0);
        return m;
    }

    static double evaluar(Modelo m, List<float[]> vx, List<Integer> vy) {
        if (vx.isEmpty()) return -1;
        int ok = 0;
        for (int k = 0; k < vx.size(); k++) if (m.identificar(vx.get(k)).clase == vy.get(k)) ok++;
        return ok / (double) vx.size();
    }

    interface Pedido { Map<String, Object> mensaje(int k); }

    /** Envia un pedido a cada ejecutor en paralelo. Si un remoto falla, su particion pasa a un ejecutor local. */
    private List<Map<String, Object>> paralelo(final List<Ejecutor> ej, final List<List<Object>> part, final Pedido p) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(ej.size());
        List<Future<Map<String, Object>>> fs = new ArrayList<Future<Map<String, Object>>>();
        for (int k = 0; k < ej.size(); k++) {
            final int kk = k;
            fs.add(pool.submit(() -> ej.get(kk).pedir(p.mensaje(kk))));
        }
        List<Map<String, Object>> r = new ArrayList<Map<String, Object>>();
        for (int k = 0; k < fs.size(); k++) {
            try {
                r.add(fs.get(k).get());
            } catch (Exception e) {
                Ejecutor caido = ej.get(k);
                Util.log("[entrenamiento] el trabajador %s fallo (%s); su particion pasa a un trabajador local", caido.nombre(), e.getCause());
                if (caido instanceof Remoto) { remotos.remove(caido); ((Remoto) caido).con.close(); }
                Local reemplazo = new Local(cascada, 2, "reemplazo-" + k);
                ej.set(k, reemplazo);
                // un trabajador nuevo no tiene datos: se re-extrae su particion y se le envia la norma
                Map<String, Object> msg = p.mensaje(k);
                if (!"EXTRAER".equals(Json.s(msg, "t"))) {
                    reemplazo.pedir(Json.m("t", "EXTRAER", "fotos", part.get(k), "aumentos", aumentos, "semilla", 1000L * k));
                    // en la fase de epocas tambien necesita la normalizacion ya calculada
                    if (ultimaNorma != null && !"NORMA".equals(Json.s(msg, "t"))) reemplazo.pedir(ultimaNorma);
                }
                r.add(reemplazo.pedir(msg));
            }
        }
        pool.shutdown();
        Map<String, Object> m0 = p.mensaje(0);
        if ("NORMA".equals(Json.s(m0, "t"))) ultimaNorma = m0;
        return r;
    }

    private volatile Map<String, Object> ultimaNorma;

    // ------------------------------------------------------------ persistencia del modelo
    int ultimaVersion() {
        File f = new File(modelos, "actual.txt");
        try { return f.exists() ? Integer.parseInt(new String(Util.leerArchivo(f), Util.UTF8).trim()) : 0; }
        catch (Exception e) { return 0; }
    }

    void publicar(Modelo m, boolean guardar) throws IOException {
        byte[] b = m.serializar();
        if (guardar) {
            Util.escribirArchivo(new File(modelos, "modelo_v" + m.version + ".bin"), b);
            Util.escribirArchivo(new File(modelos, "actual.txt"), String.valueOf(m.version).getBytes(Util.UTF8));
        }
        actualBytes = b;
        actual = m;
    }

    boolean cargarModelo() {
        int v = ultimaVersion();
        if (v == 0) return false;
        try {
            Modelo m = Modelo.deserializar(Util.leerArchivo(new File(modelos, "modelo_v" + v + ".bin")));
            publicar(m, false);
            Util.log("[entrenamiento] modelo v%d cargado de disco (%d personas, precision %.1f%%)", m.version, m.k, m.precision * 100);
            return true;
        } catch (Exception e) {
            Util.log("[entrenamiento] no se pudo cargar el modelo v%d: %s", v, e.getMessage());
            return false;
        }
    }

    void entrenarEnSegundoPlano() {
        Util.hilo("entrenamiento", new Runnable() {
            public void run() {
                try { entrenar(); }
                catch (Exception e) { Util.log("[entrenamiento] ERROR: %s", e.getMessage()); }
            }
        });
    }

    // ------------------------------------------------------------ red
    void servir() throws IOException {
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress("0.0.0.0", puerto));
        Util.log("[entrenamiento] servidor escuchando en el puerto %d (trabajadores y servidores de testeo)", puerto);
        while (true) {
            final Socket s = ss.accept();
            Util.hilo("ent-conexion", new Runnable() { public void run() { atender(s); } });
        }
    }

    private void atender(Socket s) {
        Conexion con = null;
        try {
            con = new Conexion(s);
            while (true) {
                String l = con.leerLinea();
                if (l == null) break;
                Map<String, Object> m = Json.obj(l);
                String t = Json.s(m, "t");
                if ("HOLA".equals(t)) {
                    Remoto r = new Remoto(con, Json.s(m, "nombre"), Json.i(m, "hilos"));
                    remotos.add(r);
                    Util.log("[entrenamiento] trabajador conectado: %s (%d hilos). Total: %d", r.nombre(), r.hilos, remotos.size());
                    con.enviar(Json.m("t", "BIENVENIDO"));
                    return; // la conexion queda en manos del coordinador
                }
                con.enviar(responder(m));
            }
        } catch (Exception e) {
            // cliente desconectado
        }
        if (con != null) con.close();
    }

    Map<String, Object> responder(Map<String, Object> m) throws Exception {
        String t = Json.s(m, "t");
        Modelo a = actual;
        if ("MODELO_INFO".equals(t)) {
            return a == null ? Json.m("t", "MODELO_INFO", "version", 0)
                    : Json.m("t", "MODELO_INFO", "version", a.version, "personas", Arrays.asList(a.etiquetas), "precision", a.precision, "fecha", a.fecha);
        }
        if ("MODELO_GET".equals(t)) {
            byte[] b = actualBytes;
            return Json.m("t", "MODELO", "version", a == null ? 0 : a.version, "b64", b == null ? null : Util.b64(b));
        }
        if ("AGREGAR_PERSONA".equals(t)) {
            String nombre = Util.nombreSeguro(Json.s(m, "nombre"));
            File dir = new File(dataset, nombre);
            dir.mkdirs();
            int k = 0;
            long ts = System.currentTimeMillis();
            for (String b64 : Json.cadenas(m, "imagenes")) Util.escribirArchivo(new File(dir, "foto_" + ts + "_" + (k++) + ".jpg"), Util.deB64(b64));
            Util.log("[entrenamiento] persona agregada: %s (%d fotos)", nombre, k);
            boolean re = !m.containsKey("reentrenar") || Json.b(m, "reentrenar");
            if (re) entrenarEnSegundoPlano();
            return Json.m("t", "OK", "persona", nombre, "fotos", k, "reentrenando", re);
        }
        if ("ENTRENAR".equals(t)) {
            if (m.containsKey("modo")) modo = Json.s(m, "modo");
            entrenarEnSegundoPlano();
            return Json.m("t", "OK", "modo", modo);
        }
        if ("ESTADO".equals(t)) {
            List<String> ts = new ArrayList<String>();
            for (Remoto r : remotos) ts.add(r.nombre());
            return Json.m("t", "ESTADO", "fase", fase, "modo", modo, "trabajadores", ts, "modelo", a == null ? 0 : a.version,
                    "personas", a == null ? 0 : a.k, "ultimo", ultimo);
        }
        return Json.m("t", "ERR", "msg", "tipo desconocido: " + t);
    }

    // ------------------------------------------------------------ main
    public static void main(String[] args) throws Exception {
        Map<String, List<String>> a = Util.args(args);
        ServidorEntrenamiento s = new ServidorEntrenamiento();
        s.dataset = new File(Util.arg(a, "dataset", "datos/dataset"));
        s.modelos = new File(Util.arg(a, "modelos", "modelos"));
        s.cascada = new File(Util.arg(a, "cascada", new File(s.modelos, "haarcascade_frontalface_default.xml").getPath()));
        s.puerto = Util.argInt(a, "puerto", 5000);
        s.modo = Util.arg(a, "modo", "paralelo");
        s.hilos = Util.argInt(a, "hilos", Runtime.getRuntime().availableProcessors());
        s.epocas = Util.argInt(a, "epocas", 20);
        s.ocultas = Util.argInt(a, "ocultas", 256);
        s.aumentos = Util.argInt(a, "aumentos", 6);
        s.minTrabajadores = Util.argInt(a, "trabajadores", 1);
        s.locales = Util.argInt(a, "locales", 0);
        s.lr = Util.argD(a, "lr", 0.02);
        s.umbral = (float) Util.argD(a, "umbral", 0.55);
        s.modelos.mkdirs();
        if (!s.cascada.exists()) throw new IOException("falta el clasificador Haar: " + s.cascada.getAbsolutePath());
        boolean hay = s.cargarModelo();
        if (a.containsKey("solo-entrenar")) { s.entrenar(); System.exit(0); }
        if (!hay || a.containsKey("entrenar")) s.entrenarEnSegundoPlano();
        s.servir();
    }
}
