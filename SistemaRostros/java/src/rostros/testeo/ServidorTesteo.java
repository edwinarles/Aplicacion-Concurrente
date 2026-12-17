package rostros.testeo;

import java.awt.image.BufferedImage;
import java.io.File;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import rostros.camara.LectorMjpeg;
import rostros.comun.Conexion;
import rostros.comun.Json;
import rostros.comun.ServidorHttp;
import rostros.comun.Util;
import rostros.consenso.ClienteConsenso;
import rostros.consenso.Cluster;
import rostros.vision.Imagen;
import rostros.vision.Modelo;
import rostros.vision.Orientacion;
import rostros.vision.Reconocedor;

/**
 * Servidor de testeo: consume el modelo entrenado y reconoce rostros en c camaras IP.
 *
 * - Descarga el modelo del servidor de entrenamiento (y lo cachea en disco). Cada 15 s
 *   consulta si hay una version nueva y la carga en caliente.
 * - Un hilo lector por camara (MJPEG por socket) y un hilo de procesamiento por camara que
 *   siempre toma el cuadro mas reciente (descarta los atrasados): el sistema escala con c.
 *   Un semaforo limita los cuadros procesados simultaneamente a la cantidad de nucleos.
 * - Cuando reconoce a una persona: guarda la imagen en capturas/ y envia el registro
 *   (personas, foto, fecha-hora, camara) al cluster de consenso (Raft por defecto).
 * - Monitor web en http://<ip>:8090 con el video anotado de cada camara.
 *
 * Uso: java rostros.testeo.ServidorTesteo --nombre testeo1 --entrenamiento 127.0.0.1:5000
 *        --cluster config/cluster_raft.txt [--algoritmo raft]
 *        --camara cam1=http://127.0.0.1:8101/video --camara cam2=... [--puerto 8090]
 *      Giro por camara (si la imagen llega acostada o de cabeza): --camara cel@auto=http://...
 *      o un giro fijo en sentido horario: --camara cel@90=http://...  (0, 90, 180, 270)
 */
public class ServidorTesteo {
    String nombre = "testeo1", entrenamiento = "127.0.0.1:5000";
    File capturas = new File("capturas"), cache = new File("datos/cache-modelo");
    int puerto = 8090, enfriamientoMs = 10000, minVecinos = 4;
    boolean registrarDesconocidos = false;
    Reconocedor rec;
    ClienteConsenso cliente;
    Semaphore cpu;
    final List<CamaraTesteo> camaras = new ArrayList<CamaraTesteo>();
    final LinkedList<Map<String, Object>> recientes = new LinkedList<Map<String, Object>>();
    final AtomicLong enviados = new AtomicLong(), confirmados = new AtomicLong(), fallidos = new AtomicLong();
    volatile int versionModelo = 0;

    class CamaraTesteo implements Runnable {
        final String id, url;
        Orientacion orientacion;
        final AtomicReference<byte[]> ultimo = new AtomicReference<byte[]>();
        volatile byte[] anotado;
        volatile long secuencia;
        final Object aviso = new Object();
        final LectorMjpeg lector;
        final Map<String, Long> ultimaVez = new HashMap<String, Long>();
        volatile double fps, msPorCuadro;
        volatile long procesados, detecciones;
        volatile String ultimasPersonas = "";

        CamaraTesteo(String id, String url) {
            this.id = id;
            this.url = url;
            this.lector = new LectorMjpeg(url, new LectorMjpeg.Receptor() {
                public void cuadro(byte[] jpeg) { ultimo.set(jpeg); synchronized (CamaraTesteo.this) { CamaraTesteo.this.notifyAll(); } }
            });
        }

        public void run() {
            long ventana = System.currentTimeMillis();
            int enVentana = 0;
            while (true) {
                byte[] j;
                synchronized (this) {
                    while ((j = ultimo.getAndSet(null)) == null) {
                        try { wait(1000); } catch (InterruptedException e) { return; }
                    }
                }
                try {
                    cpu.acquire();
                    long t0 = System.currentTimeMillis();
                    BufferedImage img;
                    List<Reconocedor.Deteccion> validas = new ArrayList<Reconocedor.Deteccion>();
                    try {
                        BufferedImage original = Imagen.leer(j);
                        img = orientacion.aplicar(original);
                        List<Reconocedor.Deteccion> ds = rec.modelo() == null ? new ArrayList<Reconocedor.Deteccion>() : rec.procesar(img);
                        for (Reconocedor.Deteccion d : ds) if (d.vecinos >= minVecinos) validas.add(d);
                        int maxVecinos = 0;
                        for (Reconocedor.Deteccion d : validas) maxVecinos = Math.max(maxVecinos, d.vecinos);
                        orientacion.revisar(original, maxVecinos); // solo hace algo en modo auto
                    } finally { cpu.release(); }
                    BufferedImage an = Reconocedor.anotar(img, validas);
                    anotado = Imagen.jpeg(an, 0.75f);
                    synchronized (aviso) { secuencia++; aviso.notifyAll(); }
                    long ms = System.currentTimeMillis() - t0;
                    msPorCuadro = msPorCuadro == 0 ? ms : msPorCuadro * 0.9 + ms * 0.1;
                    procesados++;
                    enVentana++;
                    long ahora = System.currentTimeMillis();
                    if (ahora - ventana >= 2000) { fps = enVentana * 1000.0 / (ahora - ventana); ventana = ahora; enVentana = 0; }
                    evaluarRegistro(img, validas, ahora);
                } catch (Exception e) {
                    Util.log("[%s] error procesando cuadro: %s", id, e);
                }
            }
        }

        /** Registra la deteccion si hay alguien reconocido que no se registro hace poco en esta camara. */
        void evaluarRegistro(BufferedImage img, List<Reconocedor.Deteccion> ds, long ahora) {
            if (ds.isEmpty()) return;
            boolean nuevo = false;
            List<String> personas = new ArrayList<String>();
            for (Reconocedor.Deteccion d : ds) {
                boolean conocido = !"Desconocido".equals(d.nombre);
                if (!conocido && !registrarDesconocidos) continue;
                personas.add(d.nombre);
                Long u = ultimaVez.get(d.nombre);
                if (u == null || ahora - u > enfriamientoMs) nuevo = true;
            }
            if (!nuevo || personas.isEmpty()) return;
            for (String p : personas) ultimaVez.put(p, ahora);
            detecciones++;
            ultimasPersonas = personas.toString();
            registrar(this, img, ds, personas, ahora);
        }
    }

    void registrar(CamaraTesteo cam, BufferedImage img, List<Reconocedor.Deteccion> ds, List<String> personas, long ts) {
        BufferedImage peq = Imagen.limitar(img, 640);
        double esc = peq.getWidth() / (double) img.getWidth();
        byte[] cuadro = Imagen.jpeg(peq, 0.75f);
        List<Object> cajas = new ArrayList<Object>(), conf = new ArrayList<Object>(), rostros = new ArrayList<Object>(), nombres = new ArrayList<Object>();
        for (Reconocedor.Deteccion d : ds) {
            cajas.add(Arrays.asList((int) (d.x * esc), (int) (d.y * esc), (int) (d.w * esc), (int) (d.h * esc), d.nombre));
            conf.add(Math.round(d.confianza * 1000) / 1000.0);
            int m = d.w / 5;
            rostros.add(Util.b64(Imagen.jpeg(Imagen.limitar(Imagen.recorteColor(img, d.x - m, d.y - m, d.w + 2 * m, d.h + 2 * m), 160), 0.8f)));
            nombres.add(d.nombre);
        }
        String rid = nombre + "-" + cam.id + "-" + ts + "-" + UUID.randomUUID().toString().substring(0, 8);
        // 1) guardar la imagen en archivo (captura local)
        try {
            String etiqueta = Util.nombreSeguro(String.join("_", personas));
            Util.escribirArchivo(new File(new File(capturas, cam.id), new java.text.SimpleDateFormat("yyyyMMdd_HHmmss").format(new java.util.Date(ts)) + "_" + etiqueta + ".jpg"),
                    Imagen.jpeg(Reconocedor.anotar(img, ds), 0.85f));
        } catch (Exception e) { Util.log("no se pudo guardar la captura: %s", e.getMessage()); }
        // 2) registrar en el cluster de consenso
        Map<String, Object> cmd = Json.m("op", "DETECCION", "rid", rid, "camara", cam.id, "servidor", nombre, "ts", ts,
                "personas", nombres, "cajas", cajas, "conf", conf, "ancho", peq.getWidth(), "alto", peq.getHeight(),
                "img", Util.b64(cuadro), "rostros", rostros);
        final Map<String, Object> ev = Json.m("ts", ts, "camara", cam.id, "personas", personas, "estado", "enviando");
        synchronized (recientes) { recientes.addFirst(ev); while (recientes.size() > 30) recientes.removeLast(); }
        enviados.incrementAndGet();
        Util.log("[%s] DETECTADO %s -> enviando al consenso", cam.id, personas);
        if (cliente == null) { ev.put("estado", "sin consenso"); return; }
        cliente.someter(rid, Json.str(cmd)).whenComplete((pos, ex) -> {
            if (ex == null) { confirmados.incrementAndGet(); ev.put("estado", "confirmado #" + pos); }
            else { fallidos.incrementAndGet(); ev.put("estado", "error: " + ex.getMessage()); }
        });
    }

    // ------------------------------------------------------------ modelo
    void actualizarModelo() {
        String[] hp = entrenamiento.split(":");
        try {
            Conexion c = Conexion.abrir(hp[0], Integer.parseInt(hp[1]), 2000);
            c.timeoutLectura(60000);
            try {
                Map<String, Object> info = c.pedir(Json.m("t", "MODELO_INFO"));
                int v = Json.i(info, "version");
                if (v > versionModelo) {
                    Map<String, Object> r = c.pedir(Json.m("t", "MODELO_GET"));
                    byte[] b = Util.deB64(Json.s(r, "b64"));
                    Modelo m = Modelo.deserializar(b);
                    Util.escribirArchivo(new File(cache, "modelo.bin"), b);
                    rec.modelo(m);
                    versionModelo = m.version;
                    Util.log("[testeo] modelo v%d cargado: %d personas (precision validacion %.1f%%)", m.version, m.k, m.precision * 100);
                }
            } finally { c.close(); }
        } catch (Exception e) {
            if (rec.modelo() == null) {
                File f = new File(cache, "modelo.bin");
                if (f.exists()) {
                    try {
                        Modelo m = Modelo.deserializar(Util.leerArchivo(f));
                        rec.modelo(m);
                        versionModelo = m.version;
                        Util.log("[testeo] servidor de entrenamiento no disponible: se usa el modelo v%d en cache", m.version);
                    } catch (Exception ex) { Util.log("[testeo] cache de modelo invalida: %s", ex.getMessage()); }
                } else Util.log("[testeo] esperando modelo del servidor de entrenamiento %s (%s)", entrenamiento, e.getMessage());
            }
        }
    }

    // ------------------------------------------------------------ monitor web
    void monitor() throws Exception {
        ServidorHttp http = new ServidorHttp(puerto);
        http.ruta("/camara/", new ServidorHttp.Manejador() {
            public void manejar(ServidorHttp.Peticion p, OutputStream out) throws Exception {
                int i = Integer.parseInt(p.ruta.replaceAll("[^0-9]", ""));
                CamaraTesteo c = camaras.get(i);
                ServidorHttp.inicioMjpeg(out);
                long visto = -1;
                while (true) {
                    byte[] j;
                    synchronized (c.aviso) {
                        while (c.secuencia == visto) c.aviso.wait(2000);
                        visto = c.secuencia;
                        j = c.anotado;
                    }
                    if (j != null) ServidorHttp.cuadroMjpeg(out, j);
                }
            }
        });
        http.ruta("/api/estado", new ServidorHttp.Manejador() {
            public void manejar(ServidorHttp.Peticion p, OutputStream out) throws Exception {
                List<Object> cs = new ArrayList<Object>();
                for (CamaraTesteo c : camaras)
                    cs.add(Json.m("id", c.id, "url", c.url, "conectada", c.lector.conectado, "recibidos", c.lector.cuadros,
                            "procesados", c.procesados, "fps", Math.round(c.fps * 10) / 10.0, "ms", Math.round(c.msPorCuadro),
                            "detecciones", c.detecciones, "ultimas", c.ultimasPersonas));
                List<Object> ev;
                synchronized (recientes) { ev = new ArrayList<Object>(recientes); }
                ServidorHttp.json(out, Json.m("servidor", nombre, "modelo", versionModelo, "camaras", cs, "enviados", enviados.get(),
                        "confirmados", confirmados.get(), "fallidos", fallidos.get(), "recientes", ev,
                        "lider", cliente == null ? -1 : cliente.lider()));
            }
        });
        http.ruta("/", new ServidorHttp.Manejador() {
            public void manejar(ServidorHttp.Peticion p, OutputStream out) throws Exception {
                ServidorHttp.html(out, PaginaTesteo.html(nombre, camaras.size()));
            }
        });
        http.iniciar();
    }

    public static void main(String[] args) throws Exception {
        Map<String, List<String>> a = Util.args(args);
        final ServidorTesteo s = new ServidorTesteo();
        s.nombre = Util.arg(a, "nombre", "testeo1");
        s.entrenamiento = Util.arg(a, "entrenamiento", "127.0.0.1:5000");
        s.puerto = Util.argInt(a, "puerto", 8090);
        s.capturas = new File(Util.arg(a, "capturas", "capturas/" + s.nombre));
        s.cache = new File(Util.arg(a, "cache", "datos/cache-modelo/" + s.nombre));
        s.enfriamientoMs = Util.argInt(a, "enfriamiento", 10) * 1000;
        s.minVecinos = Util.argInt(a, "min-vecinos", 4);
        s.registrarDesconocidos = a.containsKey("registrar-desconocidos");
        Util.prefijo = "[" + s.nombre + "] ";
        s.rec = new Reconocedor(new File(Util.arg(a, "cascada", "modelos/haarcascade_frontalface_default.xml")));
        s.cpu = new Semaphore(Util.argInt(a, "hilos", Runtime.getRuntime().availableProcessors()));
        if (!a.containsKey("sin-consenso")) {
            String alg = Util.arg(a, "algoritmo", "raft");
            s.cliente = new ClienteConsenso(Cluster.cargar(Util.arg(a, "cluster", "config/cluster_raft.txt")), ClienteConsenso.modoPara(alg));
            Util.log("[testeo] registro replicado con %s", alg);
        }
        List<String> cams = Util.argLista(a, "camara");
        if (cams.isEmpty()) cams = Arrays.asList("cam1=http://127.0.0.1:8101/video", "cam2=http://127.0.0.1:8102/video", "cam3=http://127.0.0.1:8103/video");
        for (String c : cams) {
            int eq = c.indexOf('=');
            String id = c.substring(0, eq), giro = "0";
            int arroba = id.indexOf('@');
            if (arroba >= 0) { giro = id.substring(arroba + 1); id = id.substring(0, arroba); }
            CamaraTesteo cam = s.new CamaraTesteo(id, c.substring(eq + 1));
            cam.orientacion = new Orientacion(s.rec, giro, s.minVecinos, id);
            s.camaras.add(cam);
        }
        s.actualizarModelo();
        Util.hilo("modelo", new Runnable() {
            public void run() { while (true) { Util.dormir(15000); s.actualizarModelo(); } }
        });
        for (CamaraTesteo c : s.camaras) {
            Util.hilo("lector-" + c.id, c.lector);
            Util.hilo("proceso-" + c.id, c);
            Util.log("[testeo] camara %s -> %s (giro: %s)", c.id, c.url, c.orientacion.modo());
        }
        s.monitor();
        Util.log("[testeo] monitor web en http://<ip>:%d", s.puerto);
        while (true) Thread.sleep(60000);
    }
}
