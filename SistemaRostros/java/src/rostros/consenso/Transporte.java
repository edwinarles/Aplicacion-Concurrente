package rostros.consenso;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import rostros.comun.Conexion;
import rostros.comun.Json;
import rostros.comun.Util;

/**
 * Canales salientes hacia los demas nodos. Un hilo emisor por par, con cola propia:
 * el hilo del motor de consenso nunca se bloquea por la red.
 * Opcionalmente autentica cada mensaje con HMAC-SHA256 (algoritmos bizantinos).
 */
public class Transporte {
    private final int miId;
    private final Cluster cluster;
    private final boolean firmar;
    private final Map<Integer, Par> pares = new HashMap<Integer, Par>();
    private final Map<Integer, SecretKeySpec> claves = new HashMap<Integer, SecretKeySpec>();
    public final AtomicLong mensajes = new AtomicLong(), bytes = new AtomicLong();
    private volatile boolean activo = true;

    private class Par implements Runnable {
        final Cluster.Info info;
        final LinkedBlockingQueue<String> cola = new LinkedBlockingQueue<String>(200000);
        volatile Conexion con;
        volatile boolean conectado;
        Par(Cluster.Info info) { this.info = info; }

        public void run() {
            long espera = 100;
            while (activo) {
                try {
                    con = Conexion.abrir(info.host, info.puerto, 1000);
                    con.enviar(Json.str(Json.m("t", "PEER", "id", miId)));
                    conectado = true;
                    espera = 100;
                    while (activo) {
                        String l = cola.poll(200, TimeUnit.MILLISECONDS);
                        if (l == null) continue;
                        con.escribir(l);
                        int extra = 0;
                        while (extra < 512 && (l = cola.poll()) != null) { con.escribir(l); extra++; }
                        con.vaciar();
                    }
                } catch (IOException e) {
                    // el par no esta disponible: se reintenta
                } catch (InterruptedException e) {
                    return;
                } finally {
                    if (conectado) cola.clear(); // los protocolos retransmiten lo necesario
                    conectado = false;
                    if (con != null) con.close();
                }
                Util.dormir(espera);
                espera = Math.min(1000, espera * 2);
            }
        }
    }

    public Transporte(int miId, Cluster cluster, boolean firmar, String secreto) {
        this.miId = miId;
        this.cluster = cluster;
        this.firmar = firmar;
        for (Cluster.Info i : cluster.nodos) {
            claves.put(i.id, new SecretKeySpec(Util.sha256((secreto + ":" + i.id).getBytes(Util.UTF8)), "HmacSHA256"));
            if (i.id != miId) pares.put(i.id, new Par(i));
        }
    }

    public void iniciar() {
        for (Par p : pares.values()) Util.hilo("emisor-" + miId + "->" + p.info.id, p);
    }

    public void detener() {
        activo = false;
        for (Par p : pares.values()) if (p.con != null) p.con.close();
    }

    public boolean conectado(int id) { Par p = pares.get(id); return p != null && p.conectado; }

    private String sellar(String json) {
        if (!firmar) return json;
        return "S" + mac(miId, json) + json;
    }

    private String mac(int id, String json) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(claves.get(id));
            return Util.hex(m.doFinal(json.getBytes(Util.UTF8)), 16);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    /** Verifica el sello (si corresponde) y devuelve el JSON, o null si es invalido. */
    public String abrir(int de, String linea) {
        if (!firmar) return linea.startsWith("S") ? linea.substring(33) : linea;
        if (!linea.startsWith("S") || linea.length() < 33) return null;
        String json = linea.substring(33);
        if (!claves.containsKey(de) || !mac(de, json).equals(linea.substring(1, 33))) return null;
        return json;
    }

    public void enviar(int a, Map<String, Object> m) { encolar(a, sellar(Json.str(m))); }

    public void difundir(Map<String, Object> m) {
        String l = sellar(Json.str(m));
        for (Integer id : pares.keySet()) encolar(id, l);
    }

    private void encolar(int a, String linea) {
        Par p = pares.get(a);
        if (p == null || !activo) return;
        if (!p.conectado) return; // sin conexion: se descarta (TCP + reintentos del protocolo)
        if (p.cola.offer(linea)) {
            mensajes.incrementAndGet();
            bytes.addAndGet(linea.length() + 1);
        }
    }
}
