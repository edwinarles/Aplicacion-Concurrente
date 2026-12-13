package rostros.consenso.dag;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import rostros.comun.Json;
import rostros.comun.Util;
import rostros.consenso.Motor;

/**
 * Narwhal (mempool en forma de DAG) + Bullshark (orden sin mensajes extra), n = 3f+1.
 *
 * Narwhal, por ronda r cada nodo:
 *   HDR{a,r,c,p,d}  cabecera con su lote c y referencias p a >= 2f+1 certificados de la ronda r-1
 *   VOTE{d}         cada nodo vota una sola cabecera por (autor, ronda)
 *   CERT{d,a,r,v}   con 2f+1 votos el autor difunde el certificado (disponibilidad garantizada)
 *   FQ{l} / FR{l}   pedido/respuesta de vertices faltantes (nodos atrasados o reiniciados)
 * Bullshark (version parcialmente sincrona):
 *   rondas pares tienen un lider (round-robin). El lider de la ronda r se compromete si al menos
 *   f+1 vertices certificados de la ronda r+1 lo referencian. Al comprometerlo se comprometen
 *   tambien lideres anteriores alcanzables, y se entrega la historia causal de cada uno en un
 *   orden determinista (ronda, autor). Todos los nodos honestos obtienen el mismo orden.
 */
public class MotorNarwhalBullshark extends Motor {
    static final long ESPERA_LIDER = 300, REENVIO = 1000, RETARDO_LOTE = 10, RETARDO_OCIOSO = 150;

    static class Vertice {
        int a; long r; List<String> c; List<String> p; String d;
        boolean cert; List<Object> votos;
        Map<String, Object> json() {
            return Json.m("a", a, "r", r, "c", c, "p", p, "d", d, "cert", cert, "v", votos);
        }
    }

    private final Map<String, Vertice> vertices = new HashMap<String, Vertice>();
    private final TreeMap<Long, Map<Integer, String>> certPorRonda = new TreeMap<Long, Map<Integer, String>>();
    private final Set<String> votados = new HashSet<String>();     // "autor:ronda" ya votados
    private final Set<String> entregados = new HashSet<String>();
    private final Set<String> pedidos = new HashSet<String>();
    private final List<Map<String, Object>> esperandoPadres = new ArrayList<Map<String, Object>>();
    private final ArrayList<String> pendientes = new ArrayList<String>();
    private long ronda = 1;                  // ronda de mi proxima cabecera
    private Vertice miCabecera;
    private final Set<Integer> misVotos = new HashSet<Integer>();
    private long miEnvio, listoDesde = -1, ultimoComprometido = 0, ultimoPedido;
    private long entregadosCmds = 0;

    public String nombre() { return "narwhal-bullshark"; }

    private int quorum() { return 2 * ctx.f() + 1; }
    private int liderDe(long r) { return ctx.ids().get((int) ((r / 2) % ctx.n())); }

    private static String digestCabecera(int a, long r, List<String> c, List<String> p) {
        StringBuilder sb = new StringBuilder();
        sb.append(a).append('|').append(r).append('|').append(Util.digest(c));
        for (String x : p) sb.append('|').append(x);
        return Util.digest(sb.toString());
    }

    private Map<Integer, String> ronda(long r) {
        Map<Integer, String> m = certPorRonda.get(r);
        if (m == null) { m = new HashMap<Integer, String>(); certPorRonda.put(r, m); }
        return m;
    }

    private int certsEn(long r) { Map<Integer, String> m = certPorRonda.get(r); return m == null ? 0 : m.size(); }

    // ------------------------------------------------------------ clientes
    @Override
    public void alSolicitud(Solicitud s) { pendientes.add(s.cmd()); }

    // ------------------------------------------------------------ tick: proponer cabeceras
    @Override
    public void alTick(long ahora) {
        // saltar a la ronda vigente (tras reinicio o atraso)
        long maxConQuorum = 0;
        for (Map.Entry<Long, Map<Integer, String>> e : certPorRonda.descendingMap().entrySet())
            if (e.getValue().size() >= quorum()) { maxConQuorum = e.getKey(); break; }
        if (maxConQuorum + 1 > ronda) {
            abandonarCabecera();
            ronda = maxConQuorum + 1;
            listoDesde = -1;
        }
        if (miCabecera != null) {
            if (ahora - miEnvio > REENVIO) { miEnvio = ahora; ctx.difundir(hdr(miCabecera)); }
            return;
        }
        boolean padresListos = ronda == 1 || certsEn(ronda - 1) >= quorum();
        if (!padresListos) return;
        if (listoDesde < 0) listoDesde = ahora;
        long prev = ronda - 1;
        if (prev > 0 && prev % 2 == 0 && !ronda(prev).containsKey(liderDe(prev)) && ahora - listoDesde < ESPERA_LIDER) return;
        // si hay lotes certificados aun no ordenados, avanzar rondas rapido para comprometerlos
        long retardo = pendientes.isEmpty() && sinOrdenar.isEmpty() ? RETARDO_OCIOSO : RETARDO_LOTE;
        if (pendientes.size() < ctx.lote() && ahora - listoDesde < retardo) return;
        proponer(ahora);
    }

    private void abandonarCabecera() {
        if (miCabecera != null && !miCabecera.cert) {
            pendientes.addAll(0, miCabecera.c); // sus comandos vuelven a la cola
            miCabecera = null;
        }
    }

    private void proponer(long ahora) {
        Vertice v = new Vertice();
        v.a = ctx.id();
        v.r = ronda;
        int k = Math.min(ctx.lote(), pendientes.size());
        v.c = new ArrayList<String>(pendientes.subList(0, k));
        pendientes.subList(0, k).clear();
        v.p = new ArrayList<String>();
        if (ronda > 1) {
            List<Integer> autores = new ArrayList<Integer>(ronda(ronda - 1).keySet());
            Collections.sort(autores);
            for (Integer a : autores) v.p.add(ronda(ronda - 1).get(a));
        }
        v.d = digestCabecera(v.a, v.r, v.c, v.p);
        vertices.put(v.d, v);
        votados.add(v.a + ":" + v.r);
        miCabecera = v;
        misVotos.clear();
        misVotos.add(ctx.id());
        miEnvio = ahora;
        ctx.difundir(hdr(v));
        verificarCertificado();
    }

    private Map<String, Object> hdr(Vertice v) {
        String d = ctx.bizantino() ? Util.digest("falso" + v.d) : v.d;
        return Json.m("t", "HDR", "a", v.a, "r", v.r, "c", v.c, "p", v.p, "d", d);
    }

    private void verificarCertificado() {
        if (miCabecera == null || misVotos.size() < quorum()) return;
        Vertice v = miCabecera;
        v.cert = true;
        v.votos = new ArrayList<Object>(misVotos);
        miCabecera = null;
        ctx.difundir(Json.m("t", "CERT", "d", v.d, "a", v.a, "r", v.r, "v", v.votos));
        certificado(v);
        ronda = Math.max(ronda, v.r + 1);
        listoDesde = -1;
    }

    // ------------------------------------------------------------ mensajes
    @Override
    public void alMensaje(int de, Map<String, Object> m) {
        String t = Json.s(m, "t");
        if ("HDR".equals(t)) alCabecera(de, m, true);
        else if ("VOTE".equals(t)) {
            if (miCabecera != null && miCabecera.d.equals(Json.s(m, "d"))) {
                misVotos.add(de);
                verificarCertificado();
            }
        } else if ("CERT".equals(t)) {
            if (Json.lista(m, "v").size() < quorum()) return;
            String d = Json.s(m, "d");
            Vertice v = vertices.get(d);
            if (v == null) { pedir(de, Collections.singletonList(d)); return; }
            if (!v.cert) { v.cert = true; v.votos = Json.lista(m, "v"); certificado(v); }
        } else if ("FQ".equals(t)) {
            List<Map<String, Object>> l = new ArrayList<Map<String, Object>>();
            for (String d : Json.cadenas(m, "l")) {
                Vertice v = vertices.get(d);
                if (v != null && v.cert) l.add(v.json());
            }
            if (!l.isEmpty()) ctx.enviar(de, Json.m("t", "FR", "l", l));
        } else if ("FR".equals(t)) {
            for (Object o : Json.lista(m, "l")) {
                Map<String, Object> x = Json.mapa(o);
                if (!Json.b(x, "cert") || Json.lista(x, "v").size() < quorum()) continue;
                Vertice v = crear(x);
                if (v == null) continue;
                pedidos.remove(v.d);
                Vertice ex = vertices.get(v.d);
                if (ex == null) { vertices.put(v.d, v); ex = v; }
                if (!ex.cert) { ex.cert = true; ex.votos = Json.lista(x, "v"); certificado(ex); }
            }
        }
    }

    private Vertice crear(Map<String, Object> m) {
        Vertice v = new Vertice();
        v.a = Json.i(m, "a");
        v.r = Json.l(m, "r");
        v.c = Json.cadenas(m, "c");
        v.p = Json.cadenas(m, "p");
        v.d = Json.s(m, "d");
        if (!digestCabecera(v.a, v.r, v.c, v.p).equals(v.d)) return null; // integridad
        if (v.r > 1 && v.p.size() < quorum()) return null;
        return v;
    }

    private void alCabecera(int de, Map<String, Object> m, boolean primeraVez) {
        Vertice v = crear(m);
        if (v == null || v.a != de) {
            if (primeraVez) ctx.log("cabecera invalida de %d (descartada)", de);
            return;
        }
        Vertice ex = vertices.get(v.d);
        if (ex == null) vertices.put(v.d, v);
        // para votar, los padres deben estar certificados
        List<String> faltan = new ArrayList<String>();
        for (String p : v.p) { Vertice pv = vertices.get(p); if (pv == null || !pv.cert) faltan.add(p); }
        if (!faltan.isEmpty()) {
            pedir(de, faltan);
            if (primeraVez) esperandoPadres.add(m);
            return;
        }
        String clave = v.a + ":" + v.r;
        if (votados.contains(clave)) {
            // re-envio de la misma cabecera: volver a votar (el voto pudo perderse)
            if (ex != null && ex.d.equals(v.d) && votadoDigest.contains(v.d)) ctx.enviar(de, Json.m("t", "VOTE", "d", v.d));
            return;
        }
        votados.add(clave);
        votadoDigest.add(v.d);
        ctx.enviar(de, Json.m("t", "VOTE", "d", v.d));
    }

    private final Set<String> votadoDigest = new HashSet<String>();
    private final Set<String> sinOrdenar = new HashSet<String>(); // certificados con comandos, aun no entregados

    private void pedir(int de, List<String> ds) {
        List<String> l = new ArrayList<String>();
        long ahora = ctx.ahora();
        boolean reintento = ahora - ultimoPedido > 500;
        for (String d : ds) if (pedidos.add(d) || reintento) l.add(d);
        if (reintento) ultimoPedido = ahora;
        if (!l.isEmpty()) ctx.enviar(de, Json.m("t", "FQ", "l", l));
    }

    private void certificado(Vertice v) {
        ronda(v.r).put(v.a, v.d);
        if (!v.c.isEmpty() && !entregados.contains(v.d)) sinOrdenar.add(v.d);
        // pedir padres faltantes (historia causal completa)
        List<String> faltan = new ArrayList<String>();
        for (String p : v.p) if (!vertices.containsKey(p) || !vertices.get(p).cert) faltan.add(p);
        if (!faltan.isEmpty()) {
            int origen = v.a == ctx.id() ? ctx.pares().get(0) : v.a;
            pedir(origen, faltan);
        }
        // reintentar cabeceras que esperaban padres
        if (!esperandoPadres.isEmpty()) {
            List<Map<String, Object>> copia = new ArrayList<Map<String, Object>>(esperandoPadres);
            esperandoPadres.clear();
            for (Map<String, Object> h : copia) alCabecera(Json.i(h, "a"), h, false);
            for (Map<String, Object> h : copia) {
                Vertice x = vertices.get(Json.s(h, "d"));
                if (x != null && !votados.contains(x.a + ":" + x.r) && Json.l(h, "r") >= ronda - 2) esperandoPadres.add(h);
            }
        }
        intentarComprometer();
    }

    // ------------------------------------------------------------ Bullshark: orden
    private void intentarComprometer() {
        Long maxR = certPorRonda.isEmpty() ? 0L : certPorRonda.lastKey();
        for (long r = ultimoComprometido + 2; r + 1 <= maxR; r += 2) {
            String ld = ronda(r).get(liderDe(r));
            if (ld == null) continue;
            int apoyo = 0;
            for (String d : ronda(r + 1).values()) if (vertices.get(d).p.contains(ld)) apoyo++;
            if (apoyo < ctx.f() + 1) continue;
            // compromiso directo de L(r); buscar lideres previos alcanzables (compromiso indirecto)
            ArrayDeque<String> pila = new ArrayDeque<String>();
            pila.push(ld);
            String actual = ld;
            for (long rp = r - 2; rp > ultimoComprometido; rp -= 2) {
                String lp = ronda(rp).get(liderDe(rp));
                if (lp != null && camino(actual, lp)) { pila.push(lp); actual = lp; }
            }
            // verificar que tengamos toda la historia causal antes de entregar
            for (String l : pila) if (!historiaCompleta(l)) return;
            while (!pila.isEmpty()) entregarHistoria(pila.pop());
            ultimoComprometido = r;
        }
    }

    private boolean camino(String desde, String hasta) {
        Vertice objetivo = vertices.get(hasta);
        ArrayDeque<String> cola = new ArrayDeque<String>();
        Set<String> vistos = new HashSet<String>();
        cola.add(desde);
        while (!cola.isEmpty()) {
            String d = cola.poll();
            if (d.equals(hasta)) return true;
            Vertice v = vertices.get(d);
            if (v == null || v.r <= objetivo.r) continue;
            for (String p : v.p) if (vistos.add(p)) cola.add(p);
        }
        return false;
    }

    private boolean historiaCompleta(String d) {
        ArrayDeque<String> cola = new ArrayDeque<String>();
        Set<String> vistos = new HashSet<String>();
        cola.add(d);
        List<String> faltan = new ArrayList<String>();
        while (!cola.isEmpty()) {
            String x = cola.poll();
            if (entregados.contains(x)) continue;
            Vertice v = vertices.get(x);
            if (v == null || !v.cert) { faltan.add(x); continue; }
            for (String p : v.p) if (vistos.add(p)) cola.add(p);
        }
        if (!faltan.isEmpty()) {
            long ahora = ctx.ahora();
            if (ahora - ultimoPedido > 300) { ultimoPedido = ahora; ctx.difundir(Json.m("t", "FQ", "l", faltan)); }
            return false;
        }
        return true;
    }

    private void entregarHistoria(String lider) {
        List<Vertice> h = new ArrayList<Vertice>();
        ArrayDeque<String> cola = new ArrayDeque<String>();
        Set<String> vistos = new LinkedHashSet<String>();
        cola.add(lider);
        vistos.add(lider);
        while (!cola.isEmpty()) {
            String x = cola.poll();
            if (entregados.contains(x)) continue;
            Vertice v = vertices.get(x);
            h.add(v);
            for (String p : v.p) if (vistos.add(p)) cola.add(p);
        }
        Collections.sort(h, new Comparator<Vertice>() {
            public int compare(Vertice a, Vertice b) {
                if (a.r != b.r) return a.r < b.r ? -1 : 1;
                return a.a - b.a;
            }
        });
        for (Vertice v : h) {
            entregados.add(v.d);
            sinOrdenar.remove(v.d);
            entregadosCmds += v.c.size();
            ctx.entregar(v.d, v.c);
        }
    }

    @Override
    public Map<String, Object> estado() {
        long maxR = certPorRonda.isEmpty() ? 0 : certPorRonda.lastKey();
        return Json.m("rol", "VALIDADOR", "lider", liderDe(ronda - (ronda % 2)), "termino", ronda,
                "log", maxR, "commit", ultimoComprometido, "vertices", vertices.size(), "pendientes", pendientes.size());
    }
}
