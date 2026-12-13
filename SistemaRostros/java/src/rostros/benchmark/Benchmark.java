package rostros.benchmark;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

import rostros.comun.Json;
import rostros.comun.Util;
import rostros.consenso.ClienteConsenso;
import rostros.consenso.Cluster;
import rostros.consenso.Nodo;

/**
 * Comparacion de algoritmos de consenso (Raft, Multi-Paxos, PBFT, Narwhal+Bullshark).
 * Levanta clusters reales (sockets TCP en localhost), envia N transacciones con una ventana
 * de peticiones en vuelo y mide: rendimiento (tx/s), latencia (media, p50, p95, p99),
 * mensajes y bytes por transaccion, consistencia final (hash de estado) y recuperacion ante
 * la caida del lider. Si una carga supera el limite de tiempo se detiene y se predice el total.
 *
 * Uso: java rostros.benchmark.Benchmark [--algoritmos raft,paxos,pbft,narwhal]
 *        [--cargas 1000,10000,100000,1000000] [--limite-min 10] [--ventana 2000]
 *        [--nodos-cft 3] [--sin-falla] [--salida resultados]
 */
public class Benchmark {
    static int puertoBase = 7100;

    public static class Resultado {
        String algoritmo; int nodos; long carga, completadas; double segundos, tps;
        double latMedia, p50, p95, p99, msgsPorTx, kbPorTx; boolean consistente, cortado;
        double prediccionSeg; String nota = "";
        Map<String, Object> json() {
            return Json.m("algoritmo", algoritmo, "nodos", nodos, "carga", carga, "completadas", completadas,
                    "segundos", r2(segundos), "tps", r2(tps), "lat_media_ms", r2(latMedia), "p50_ms", r2(p50),
                    "p95_ms", r2(p95), "p99_ms", r2(p99), "msgs_por_tx", r2(msgsPorTx), "kb_por_tx", r2(kbPorTx),
                    "consistente", consistente, "cortado", cortado, "prediccion_seg", r2(prediccionSeg), "nota", nota);
        }
    }

    static double r2(double x) { return Math.round(x * 100) / 100.0; }

    static int nodosPara(String alg, int nodosCft) {
        return alg.equals("pbft") || alg.equals("narwhal") ? 4 : nodosCft;
    }

    static List<Nodo> levantar(String alg, Cluster c, File dir, boolean persistir) throws Exception {
        List<Nodo> nodos = new ArrayList<Nodo>();
        for (Cluster.Info i : c.nodos) {
            Nodo.Opciones op = new Nodo.Opciones();
            op.algoritmo = alg;
            op.dirDatos = dir;
            op.monitor = false;
            op.persistir = persistir;
            Nodo n = new Nodo(i.id, c, op);
            n.iniciar();
            nodos.add(n);
        }
        return nodos;
    }

    static int esperarLider(List<Nodo> nodos, long timeoutMs) {
        long fin = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < fin) {
            for (Nodo n : nodos) {
                if (!n.activo()) continue;
                Object rol = n.estado().get("rol");
                if ("LIDER".equals(rol) || "PRIMARIO".equals(rol) || "VALIDADOR".equals(rol)) {
                    // en DAG/PBFT basta con que los pares esten conectados
                    String pares = String.valueOf(n.estado().get("pares"));
                    if (!"LIDER".equals(rol) && !pares.startsWith(String.valueOf(nodos.size() - 1))) continue;
                    return n.id();
                }
            }
            Util.dormir(50);
        }
        return -1;
    }

    static boolean esperarConsistencia(List<Nodo> nodos, long minAplicados, long timeoutMs) {
        long fin = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < fin) {
            String h = null;
            long a = -1;
            boolean ok = true;
            for (Nodo n : nodos) {
                if (!n.activo()) continue; // los nodos caidos no cuentan
                long ap = n.maquina().aplicados();
                if (ap < minAplicados) { ok = false; break; }
                if (h == null) { h = n.maquina().hash(); a = ap; }
                else if (!h.equals(n.maquina().hash()) || a != ap) { ok = false; break; }
            }
            if (ok) return true;
            Util.dormir(100);
        }
        return false;
    }

    /** Ejecuta una carga. falla(nodos, clientePorcentaje) permite inyectar caidas. */
    static Resultado correr(String alg, int n, long carga, int ventana, long limiteMs, boolean persistir,
                            File dirBase, BiConsumer<List<Nodo>, Long> alProgreso) throws Exception {
        int base = puertoBase;
        puertoBase += 10;
        Cluster c = Cluster.local(n, base);
        File dir = new File(dirBase, alg + "-" + carga + "-" + System.nanoTime());
        List<Nodo> nodos = levantar(alg, c, dir, persistir);
        Resultado r = new Resultado();
        r.algoritmo = alg; r.nodos = n; r.carga = carga;
        try {
            if (esperarLider(nodos, 15000) < 0) throw new IllegalStateException("no se formo el cluster");
            Util.dormir(300);
            final ClienteConsenso cli = new ClienteConsenso(c, ClienteConsenso.modoPara(alg));
            cli.timeoutIntento = 4000;
            cli.timeoutTotal = 120000;
            long msgs0 = 0, bytes0 = 0;
            for (Nodo x : nodos) { msgs0 += x.transporte().mensajes.get(); bytes0 += x.transporte().bytes.get(); }
            final long[] lat = new long[(int) carga];
            final Semaphore sem = new Semaphore(ventana);
            final AtomicLong hechas = new AtomicLong(), errores = new AtomicLong();
            final long t0 = System.nanoTime();
            long enviadas = 0;
            long fin = System.currentTimeMillis() + limiteMs;
            long ultimoAviso = System.currentTimeMillis();
            String prefijoRid = alg.substring(0, 2) + Long.toString(System.nanoTime() % 100000, 36) + "-";
            for (long k = 0; k < carga; k++) {
                while (!sem.tryAcquire(50, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    if (System.currentTimeMillis() > fin) break;
                }
                if (System.currentTimeMillis() > fin) { r.cortado = true; break; }
                final int idx = (int) k;
                final long ini = System.nanoTime();
                String rid = prefijoRid + k;
                String cmd = "{\"op\":\"BENCH\",\"rid\":\"" + rid + "\",\"v\":" + k + "}";
                cli.someter(rid, cmd).whenComplete((pos, ex) -> {
                    if (ex == null) { lat[idx] = System.nanoTime() - ini; hechas.incrementAndGet(); }
                    else errores.incrementAndGet();
                    sem.release();
                });
                enviadas++;
                if (alProgreso != null) alProgreso.accept(nodos, k);
                if (System.currentTimeMillis() - ultimoAviso > 5000) {
                    ultimoAviso = System.currentTimeMillis();
                    double s = (System.nanoTime() - t0) / 1e9;
                    Util.log("   %s carga=%d: %d confirmadas (%.0f tx/s)", alg, carga, hechas.get(), hechas.get() / s);
                }
            }
            // esperar las que siguen en vuelo
            while (hechas.get() + errores.get() < enviadas && System.currentTimeMillis() < fin + 30000) Util.dormir(10);
            double seg = (System.nanoTime() - t0) / 1e9;
            r.completadas = hechas.get();
            r.segundos = seg;
            r.tps = r.completadas / seg;
            long[] ok = new long[(int) r.completadas];
            int j = 0;
            for (long x : lat) if (x > 0 && j < ok.length) ok[j++] = x;
            Arrays.sort(ok, 0, j);
            double suma = 0;
            for (int q = 0; q < j; q++) suma += ok[q];
            r.latMedia = j == 0 ? 0 : suma / j / 1e6;
            r.p50 = j == 0 ? 0 : ok[(int) (j * 0.50)] / 1e6;
            r.p95 = j == 0 ? 0 : ok[Math.min(j - 1, (int) (j * 0.95))] / 1e6;
            r.p99 = j == 0 ? 0 : ok[Math.min(j - 1, (int) (j * 0.99))] / 1e6;
            long msgs = 0, bytes = 0;
            for (Nodo x : nodos) { msgs += x.transporte().mensajes.get(); bytes += x.transporte().bytes.get(); }
            r.msgsPorTx = r.completadas == 0 ? 0 : (double) (msgs - msgs0) / r.completadas;
            r.kbPorTx = r.completadas == 0 ? 0 : (bytes - bytes0) / 1024.0 / r.completadas;
            if (r.cortado) r.prediccionSeg = r.tps > 0 ? carga / r.tps : 0;
            r.consistente = esperarConsistencia(nodos, r.completadas, 20000);
            if (errores.get() > 0) r.nota += errores.get() + " transacciones sin confirmar. ";
            cli.close();
        } finally {
            for (Nodo x : nodos) x.detener();
            Util.dormir(300);
            borrar(dir);
        }
        return r;
    }

    static void borrar(File f) {
        File[] hijos = f.listFiles();
        if (hijos != null) for (File h : hijos) borrar(h);
        f.delete();
    }

    /** Prueba de tolerancia a fallos: se cae el lider/primario a mitad de la carga. */
    static Resultado correrConFalla(String alg, int n, long carga, int ventana, File dirBase) throws Exception {
        final boolean[] hecho = {false};
        final long cuando = carga / 3;
        final long[] tCaida = {0};
        final int[] caido = {-1};
        Resultado r = correr(alg, n, carga, ventana, 5 * 60000L, true, dirBase, (nodos, k) -> {
            if (!hecho[0] && k >= cuando) {
                hecho[0] = true;
                Nodo victima = nodos.get(0);
                for (Nodo x : nodos) {
                    Object rol = x.estado().get("rol");
                    if ("LIDER".equals(rol) || "PRIMARIO".equals(rol)) victima = x;
                }
                caido[0] = victima.id();
                tCaida[0] = System.currentTimeMillis();
                Util.log("   >>> se detiene el nodo %d (%s) para simular una caida", victima.id(), victima.estado().get("rol"));
                victima.detener();
            }
        });
        r.nota = "nodo " + caido[0] + " caido al 33% de la carga. " + r.nota;
        return r;
    }

    public static void main(String[] args) throws Exception {
        Map<String, List<String>> a = Util.args(args);
        String[] algs = Util.arg(a, "algoritmos", "raft,paxos,pbft,narwhal").split(",");
        String[] cargasTxt = Util.arg(a, "cargas", "1000,10000,100000,1000000").split(",");
        long limiteMs = (long) (Util.argD(a, "limite-min", 10) * 60000);
        int ventana = Util.argInt(a, "ventana", 2000);
        int nodosCft = Util.argInt(a, "nodos-cft", 3);
        boolean persistir = !a.containsKey("sin-persistencia");
        File salida = new File(Util.arg(a, "salida", "resultados"));
        salida.mkdirs();
        File dirDatos = new File(salida, "tmp-nodos");

        List<Resultado> res = new ArrayList<Resultado>();
        List<Resultado> fallas = new ArrayList<Resultado>();
        for (String alg : algs) {
            alg = alg.trim().toLowerCase();
            int n = nodosPara(alg, nodosCft);
            for (String ct : cargasTxt) {
                long carga = Long.parseLong(ct.trim());
                Util.log("== %s (n=%d) carga=%d ==", alg, n, carga);
                Resultado r = correr(alg, n, carga, ventana, limiteMs, persistir, dirDatos, null);
                res.add(r);
                Util.log("   -> %s", Json.str(r.json()));
                guardar(salida, res, fallas);
                System.gc();
            }
            if (!a.containsKey("sin-falla")) {
                long cf = Long.parseLong(Util.arg(a, "carga-falla", "20000"));
                Util.log("== %s: prueba de caida del lider (carga=%d) ==", alg, cf);
                Resultado r = correrConFalla(alg, n, cf, ventana, dirDatos);
                fallas.add(r);
                Util.log("   -> %s", Json.str(r.json()));
                guardar(salida, res, fallas);
            }
        }
        borrar(dirDatos);
        Util.log("Resultados en %s (benchmark.csv, benchmark.json, benchmark.html)", salida.getAbsolutePath());
        System.exit(0);
    }

    static void guardar(File salida, List<Resultado> res, List<Resultado> fallas) throws Exception {
        StringBuilder csv = new StringBuilder("tipo,algoritmo,nodos,carga,completadas,segundos,tps,lat_media_ms,p50_ms,p95_ms,p99_ms,msgs_por_tx,kb_por_tx,consistente,cortado,prediccion_seg,nota\n");
        List<Object> todos = new ArrayList<Object>();
        for (int t = 0; t < 2; t++) {
            for (Resultado r : t == 0 ? res : fallas) {
                csv.append(t == 0 ? "carga" : "falla").append(',').append(r.algoritmo).append(',').append(r.nodos).append(',')
                        .append(r.carga).append(',').append(r.completadas).append(',').append(r2(r.segundos)).append(',')
                        .append(r2(r.tps)).append(',').append(r2(r.latMedia)).append(',').append(r2(r.p50)).append(',')
                        .append(r2(r.p95)).append(',').append(r2(r.p99)).append(',').append(r2(r.msgsPorTx)).append(',')
                        .append(r2(r.kbPorTx)).append(',').append(r.consistente).append(',').append(r.cortado).append(',')
                        .append(r2(r.prediccionSeg)).append(",\"").append(r.nota.replace("\"", "'")).append("\"\n");
                Map<String, Object> j = r.json();
                j.put("tipo", t == 0 ? "carga" : "falla");
                todos.add(j);
            }
        }
        Util.escribirArchivo(new File(salida, "benchmark.csv"), csv.toString().getBytes(Util.UTF8));
        Map<String, Object> doc = new LinkedHashMap<String, Object>();
        doc.put("fecha", Util.fecha(System.currentTimeMillis()));
        doc.put("resultados", todos);
        Util.escribirArchivo(new File(salida, "benchmark.json"), Json.str(doc).getBytes(Util.UTF8));
        Util.escribirArchivo(new File(salida, "benchmark.html"), Reporte.html(doc).getBytes(Util.UTF8));
    }
}
