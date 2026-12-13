package rostros.consenso;

import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import rostros.comun.Conexion;
import rostros.comun.Json;
import rostros.comun.Util;

/**
 * Cliente del modulo de consenso (lo usan el servidor de testeo, el vigilante y el benchmark).
 * - Modo LIDER (raft, paxos): envia al lider; sigue REDIRECT; si un nodo no responde prueba otro.
 * - Modo BFT (pbft): envia a todos y acepta cuando f+1 replicas responden la misma posicion.
 * - Modo UNO (narwhal): envia a un nodo (reparto round-robin); si falla, a otro.
 * Los reintentos usan el mismo rid: la maquina de estado descarta duplicados.
 */
public class ClienteConsenso implements Closeable {
    public enum Modo { LIDER, BFT, UNO }

    public static Modo modoPara(String algoritmo) {
        String a = algoritmo.toLowerCase();
        if (a.equals("pbft")) return Modo.BFT;
        if (a.equals("narwhal") || a.equals("bullshark") || a.equals("dag")) return Modo.UNO;
        return Modo.LIDER;
    }

    public interface Callback { void respuesta(Map<String, Object> m); }

    private final Cluster cluster;
    private final Modo modo;
    private final List<Integer> ids;
    private final ConcurrentHashMap<Integer, Canal> canales = new ConcurrentHashMap<Integer, Canal>();
    private final ConcurrentHashMap<Integer, Long> caidoHasta = new ConcurrentHashMap<Integer, Long>();
    private final ConcurrentHashMap<String, Intento> intentos = new ConcurrentHashMap<String, Intento>();
    private final AtomicLong secuencia = new AtomicLong();
    private final AtomicInteger rr = new AtomicInteger();
    private volatile int lider = -1;
    private volatile boolean activo = true;
    public volatile long timeoutIntento = 3000, timeoutTotal = 60000;

    public ClienteConsenso(Cluster cluster, Modo modo) {
        this.cluster = cluster;
        this.modo = modo;
        this.ids = cluster.ids();
        Util.hilo("cliente-reintentos", new Runnable() { public void run() { barrido(); } });
    }

    public Modo modo() { return modo; }
    public int lider() { return lider; }
    public int pendientes() { return intentos.size(); }

    // ------------------------------------------------------------ canales
    private class Canal {
        final int nodo;
        final Conexion con;
        final ConcurrentHashMap<Long, Callback> esperas = new ConcurrentHashMap<Long, Callback>();

        Canal(int nodo, Conexion con) {
            this.nodo = nodo;
            this.con = con;
            Util.hilo("cliente-lector-" + nodo, new Runnable() { public void run() { leer(); } });
        }

        void leer() {
            try {
                String l;
                while ((l = con.leerLinea()) != null) {
                    Map<String, Object> m = Json.obj(l);
                    Callback cb = esperas.remove(Json.l(m, "req"));
                    if (cb != null) cb.respuesta(m);
                }
            } catch (Exception e) {
                // conexion perdida
            } finally {
                cerrar();
            }
        }

        void cerrar() {
            con.close();
            canales.remove(nodo, this);
            for (Long k : esperas.keySet()) {
                Callback cb = esperas.remove(k);
                if (cb != null) cb.respuesta(Json.m("t", "CAIDO", "nodo", nodo));
            }
        }

        boolean enviar(Map<String, Object> m, Callback cb) {
            long req = secuencia.incrementAndGet();
            m.put("req", req);
            esperas.put(req, cb);
            try {
                con.enviar(m);
                return true;
            } catch (IOException e) {
                esperas.remove(req);
                cerrar();
                return false;
            }
        }
    }

    private Canal canal(int nodo) {
        Canal c = canales.get(nodo);
        if (c != null) return c;
        Long hasta = caidoHasta.get(nodo);
        if (hasta != null && hasta > System.currentTimeMillis()) return null;
        synchronized (this) {
            c = canales.get(nodo);
            if (c != null) return c;
            Cluster.Info i = cluster.info(nodo);
            if (i == null) return null;
            try {
                c = new Canal(nodo, Conexion.abrir(i.host, i.puerto, 700));
                canales.put(nodo, c);
                caidoHasta.remove(nodo);
                return c;
            } catch (IOException e) {
                caidoHasta.put(nodo, System.currentTimeMillis() + 1000);
                return null;
            }
        }
    }

    /** Envia un mensaje a un nodo; el callback recibe la respuesta o {t:CAIDO}. */
    public void enviarA(int nodo, Map<String, Object> m, Callback cb) {
        Canal c = canal(nodo);
        if (c == null || !c.enviar(m, cb)) cb.respuesta(Json.m("t", "CAIDO", "nodo", nodo));
    }

    /** Peticion sincronica con timeout; null si el nodo no responde. */
    public Map<String, Object> pedir(int nodo, Map<String, Object> m, long timeoutMs) {
        final CompletableFuture<Map<String, Object>> f = new CompletableFuture<Map<String, Object>>();
        enviarA(nodo, m, new Callback() { public void respuesta(Map<String, Object> r) { f.complete(r); } });
        try {
            Map<String, Object> r = f.get(timeoutMs, TimeUnit.MILLISECONDS);
            return "CAIDO".equals(Json.s(r, "t")) ? null : r;
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------ someter comandos
    private class Intento {
        final String rid, cmd;
        final CompletableFuture<Long> futuro = new CompletableFuture<Long>();
        final long inicio = System.currentTimeMillis();
        long ultimoEnvio, proximo;
        int nodo;
        final Map<Long, Set<Integer>> votos = new HashMap<Long, Set<Integer>>();

        Intento(String rid, String cmd) { this.rid = rid; this.cmd = cmd; }
    }

    /** Somete un comando al registro replicado. El futuro devuelve la posicion en el registro. */
    public CompletableFuture<Long> someter(String rid, String cmd) {
        Intento in = new Intento(rid, cmd);
        intentos.put(rid, in);
        synchronized (in) {
            if (modo == Modo.UNO) in.nodo = ids.get(Math.abs(rr.getAndIncrement()) % ids.size());
            else {
                int l = lider;
                in.nodo = l >= 0 ? l : ids.get(Math.abs(rr.getAndIncrement()) % ids.size());
            }
            enviarIntento(in);
        }
        return in.futuro;
    }

    private void enviarIntento(final Intento in) {
        in.ultimoEnvio = System.currentTimeMillis();
        in.proximo = Long.MAX_VALUE;
        if (modo == Modo.BFT) {
            for (final Integer n : ids) {
                enviarA(n, Json.m("t", "SUBMIT", "rid", in.rid, "cmd", in.cmd), new Callback() {
                    public void respuesta(Map<String, Object> m) { alResponder(in, n, m); }
                });
            }
        } else {
            final int n = in.nodo;
            enviarA(n, Json.m("t", "SUBMIT", "rid", in.rid, "cmd", in.cmd), new Callback() {
                public void respuesta(Map<String, Object> m) { alResponder(in, n, m); }
            });
        }
    }

    private void alResponder(Intento in, int nodo, Map<String, Object> m) {
        String t = Json.s(m, "t");
        synchronized (in) {
            if (in.futuro.isDone()) return;
            if ("OK".equals(t)) {
                long pos = Json.l(m, "pos");
                if (modo == Modo.BFT) {
                    Set<Integer> s = in.votos.get(pos);
                    if (s == null) { s = new HashSet<Integer>(); in.votos.put(pos, s); }
                    s.add(nodo);
                    if (s.size() < cluster.f() + 1) return;
                } else if (modo == Modo.LIDER) lider = nodo;
                intentos.remove(in.rid);
                in.futuro.complete(pos);
            } else if (modo == Modo.BFT) {
                // en BFT se espera a las demas replicas; el barrido reintenta si hace falta
            } else if ("REDIRECT".equals(t)) {
                int l = Json.i(m, "lider");
                if (cluster.info(l) == null) { in.nodo = siguienteNodo(in.nodo); in.proximo = System.currentTimeMillis() + 100; return; }
                lider = l;
                in.nodo = l;
                enviarIntento(in);
            } else { // ERR o CAIDO: probar otro nodo en breve
                if (nodo == lider && "CAIDO".equals(t)) lider = -1;
                in.nodo = siguienteNodo(in.nodo);
                in.proximo = System.currentTimeMillis() + ("CAIDO".equals(t) ? 50 : 150);
            }
        }
    }

    private int siguienteNodo(int actual) {
        int k = ids.indexOf(actual);
        return ids.get((k + 1) % ids.size());
    }

    private void barrido() {
        while (activo) {
            Util.dormir(20);
            long ahora = System.currentTimeMillis();
            for (Intento in : intentos.values()) {
                synchronized (in) {
                    if (in.futuro.isDone()) { intentos.remove(in.rid); continue; }
                    if (ahora - in.inicio > timeoutTotal) {
                        intentos.remove(in.rid);
                        in.futuro.completeExceptionally(new IOException("tiempo agotado para " + in.rid));
                    } else if (ahora >= in.proximo) {
                        enviarIntento(in);
                    } else if (ahora - in.ultimoEnvio > timeoutIntento) {
                        if (modo != Modo.BFT) {
                            if (in.nodo == lider) lider = -1;
                            in.nodo = siguienteNodo(in.nodo);
                        }
                        enviarIntento(in);
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------ consultas con tolerancia a fallos
    private List<Integer> ordenPreferido() {
        List<Integer> r = new ArrayList<Integer>();
        int l = lider;
        if (l >= 0) r.add(l);
        int ini = Math.abs(rr.get()) % ids.size();
        for (int k = 0; k < ids.size(); k++) {
            int n = ids.get((ini + k) % ids.size());
            if (!r.contains(n)) r.add(n);
        }
        return r;
    }

    /** Lista registros (pos > desde) desde el primer nodo que responda. */
    public Map<String, Object> listar(long desde, int max) {
        for (Integer n : ordenPreferido()) {
            Map<String, Object> r = pedir(n, Json.m("t", "LISTAR", "desde", desde, "max", max), 2500);
            if (r != null && "REGISTROS".equals(Json.s(r, "t"))) return r;
        }
        return null;
    }

    public byte[] imagen(String nombre) {
        for (Integer n : ordenPreferido()) {
            Map<String, Object> r = pedir(n, Json.m("t", "IMG", "nombre", nombre), 2500);
            if (r != null && r.get("b64") != null) return Util.deB64(Json.s(r, "b64"));
        }
        return null;
    }

    /** Estado de todos los nodos (consultas en paralelo). */
    public List<Map<String, Object>> estados() {
        final Map<Integer, CompletableFuture<Map<String, Object>>> fs = new HashMap<Integer, CompletableFuture<Map<String, Object>>>();
        for (final Integer n : ids) {
            final CompletableFuture<Map<String, Object>> f = new CompletableFuture<Map<String, Object>>();
            fs.put(n, f);
            Util.hilo("estado-" + n, new Runnable() {
                public void run() { f.complete(pedir(n, Json.m("t", "ESTADO"), 800)); }
            });
        }
        List<Map<String, Object>> r = new ArrayList<Map<String, Object>>();
        for (Integer n : ids) {
            Map<String, Object> e = null;
            try { e = fs.get(n).get(2000, TimeUnit.MILLISECONDS); } catch (Exception ex) { /* caido */ }
            if (e == null) e = Json.m("id", n, "caido", true);
            Cluster.Info i = cluster.info(n);
            e.put("dir", i.dir());
            if (!e.containsKey("lenguaje")) e.put("lenguaje", i.lenguaje);
            r.add(e);
        }
        return r;
    }

    public void close() {
        activo = false;
        for (Canal c : canales.values()) c.cerrar();
    }
}
