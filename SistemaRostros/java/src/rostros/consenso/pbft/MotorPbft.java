package rostros.consenso.pbft;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import rostros.comun.Json;
import rostros.comun.Util;
import rostros.consenso.Motor;

/**
 * PBFT - Practical Byzantine Fault Tolerance (Castro & Liskov), n = 3f+1.
 *
 * Caso normal:  cliente -> todas las replicas (SUBMIT)
 *               primario: PP{v,s,d,c}  (pre-prepare con el lote)
 *               replicas: P{v,s,d}     (prepare)  -> "preparado" con PP + 2f P
 *                         C{v,s,d}     (commit)   -> "comprometido" con 2f+1 C
 *               ejecucion en orden de s; cada replica responde al cliente (el cliente espera f+1).
 * Checkpoint:   CK{s,h} cada K secuencias; estable con 2f+1 iguales (recolecta basura).
 * Cambio vista: VC{v,ck,P} ; el nuevo primario con 2f+1 VC envia NV{v,O,ck}.
 * Transferencia de estado (replicas atrasadas o reiniciadas): SQ{d} -> SR{l:[{s,d,c}],v};
 *               se acepta cada secuencia cuando f+1 replicas reportan el mismo digest.
 * Todos los mensajes van autenticados con HMAC (ver Transporte).
 */
public class MotorPbft extends Motor {
    static final int K_CHECKPOINT = 64, VENTANA = 256;
    static final long T_VISTA = 2500;

    static class Cert {
        long v; String d; List<String> c;
        boolean pp, preparado, comprometido;
        Set<Integer> p = new HashSet<Integer>(), cm = new HashSet<Integer>();
        Map<String, Set<Integer>> pOtros = new HashMap<String, Set<Integer>>(); // prepares que llegan antes del PP
        Map<String, Set<Integer>> cOtros = new HashMap<String, Set<Integer>>();
    }

    private long vista = 0;
    private boolean enCambio = false;
    private long vistaObjetivo = 0, inicioCambio = 0;
    private long siguienteSeq = 1, ejecutado = 0, estable = 0;
    private byte[] cadena = new byte[32];
    private final TreeMap<Long, Cert> certs = new TreeMap<Long, Cert>();
    private final TreeMap<Long, Object[]> ejecutados = new TreeMap<Long, Object[]>(); // s -> {d, cmds}
    private final LinkedHashMap<String, String> pendientes = new LinkedHashMap<String, String>(); // rid -> cmd
    private final Set<String> asignados = new HashSet<String>();
    private final Map<Long, Map<String, Set<Integer>>> checkpoints = new HashMap<Long, Map<String, Set<Integer>>>();
    private final Map<Long, Map<Integer, Map<String, Object>>> cambios = new HashMap<Long, Map<Integer, Map<String, Object>>>();
    private final Map<Long, Map<String, Set<Integer>>> votosSync = new HashMap<Long, Map<String, Set<Integer>>>();
    private final Map<String, List<String>> valoresSync = new HashMap<String, List<String>>();
    private final Map<Long, Set<Integer>> vistasReportadas = new HashMap<Long, Set<Integer>>();
    private long ultimoProgreso, ultimaSync, maxSeqVisto = 0;
    private Almacen alm;

    public String nombre() { return "pbft"; }

    @Override
    public void iniciar(Contexto c) {
        super.iniciar(c);
        alm = new Almacen(new File(c.dir(), "pbft-ejecutados.jsonl"), c.persistir());
        for (String l : alm.leer()) {
            Map<String, Object> m = Json.obj(l);
            ejecutar(Json.l(m, "s"), Json.s(m, "d"), Json.cadenas(m, "c"), false);
        }
        if (ejecutado > 0) ctx.log("recuperado de disco: ejecutado hasta s=%d", ejecutado);
        siguienteSeq = ejecutado + 1;
        ultimoProgreso = c.ahora();
    }

    private int primario(long v) { return ctx.ids().get((int) (v % ctx.n())); }
    private boolean soyPrimario() { return primario(vista) == ctx.id(); }
    private int quorum() { return 2 * ctx.f() + 1; }

    private String corromper(String d) { return ctx.bizantino() ? Util.digest("falso" + d) : d; }

    private Cert cert(long s) {
        Cert c = certs.get(s);
        if (c == null) { c = new Cert(); certs.put(s, c); }
        return c;
    }

    // ------------------------------------------------------------ clientes
    @Override
    public void alSolicitud(Solicitud s) {
        if (!pendientes.containsKey(s.rid()) && !asignados.contains(s.rid())) pendientes.put(s.rid(), s.cmd());
        if (pendientes.size() == 1) ultimoProgreso = Math.max(ultimoProgreso, ctx.ahora());
    }

    // ------------------------------------------------------------ tick
    @Override
    public void alTick(long ahora) {
        if (!enCambio && soyPrimario()) {
            while (siguienteSeq <= ejecutado + VENTANA) {
                List<String> lote = new ArrayList<String>();
                for (Iterator<Map.Entry<String, String>> it = pendientes.entrySet().iterator(); it.hasNext() && lote.size() < ctx.lote(); ) {
                    Map.Entry<String, String> e = it.next();
                    if (asignados.add(e.getKey())) lote.add(e.getValue());
                }
                if (lote.isEmpty()) break;
                long s = siguienteSeq++;
                String d = Util.digest(lote);
                Cert c = cert(s);
                c.v = vista; c.d = d; c.c = lote; c.pp = true;
                ctx.difundir(Json.m("t", "PP", "v", vista, "s", s, "d", corromper(d), "c", lote));
                if (ctx.bizantino()) ctx.log("(bizantino) envio PRE-PREPARE con digest falso s=%d", s);
                revisar(s, c);
            }
        }
        // temporizador de cambio de vista: hay peticiones pendientes y no hay progreso
        boolean hayPend = !pendientes.isEmpty();
        if (!enCambio && hayPend && ahora - ultimoProgreso > T_VISTA) iniciarCambio(vista + 1);
        else if (enCambio && ahora - inicioCambio > 2 * T_VISTA) iniciarCambio(vistaObjetivo + 1);
        // atraso detectado: pedir transferencia de estado
        if (maxSeqVisto > ejecutado && ahora - ultimoProgreso > 800 && ahora - ultimaSync > 600) {
            ultimaSync = ahora;
            ctx.difundir(Json.m("t", "SQ", "d", ejecutado + 1));
        }
        alm.vaciar();
    }

    // ------------------------------------------------------------ caso normal
    @Override
    public void alMensaje(int de, Map<String, Object> m) {
        String t = Json.s(m, "t");
        long v = Json.l(m, "v"), s = Json.l(m, "s");
        if ("PP".equals(t) || "P".equals(t) || "C".equals(t)) {
            if (s > maxSeqVisto && s <= ejecutado + 4L * VENTANA) maxSeqVisto = s;
            if (v != vista || enCambio || s <= estable || s > ejecutado + 4L * VENTANA) return;
        }
        if ("PP".equals(t)) alPrePrepare(de, v, s, Json.s(m, "d"), Json.cadenas(m, "c"));
        else if ("P".equals(t)) {
            if (de == primario(v)) return; // el primario no envia prepare
            Cert c = cert(s);
            if (c.pp && c.d.equals(Json.s(m, "d"))) c.p.add(de);
            else agregarVoto(c.pOtros, Json.s(m, "d"), de);
            revisar(s, c);
        } else if ("C".equals(t)) {
            Cert c = cert(s);
            if (c.pp && c.d.equals(Json.s(m, "d"))) c.cm.add(de);
            else agregarVoto(c.cOtros, Json.s(m, "d"), de);
            revisar(s, c);
        } else if ("CK".equals(t)) alCheckpoint(de, s, Json.s(m, "h"));
        else if ("VC".equals(t)) alCambioVista(de, m);
        else if ("NV".equals(t)) alNuevaVista(de, m);
        else if ("SQ".equals(t)) alPedidoSync(de, Json.l(m, "d"));
        else if ("SR".equals(t)) alRespuestaSync(de, m);
    }

    private static void agregarVoto(Map<String, Set<Integer>> m, String d, int de) {
        Set<Integer> x = m.get(d);
        if (x == null) { x = new HashSet<Integer>(); m.put(d, x); }
        x.add(de);
    }

    private void alPrePrepare(int de, long v, long s, String d, List<String> c) {
        if (de != primario(v)) return;
        Cert ce = cert(s);
        if (ce.pp && ce.v == v) return;                                   // ya aceptado en esta vista
        if (!Util.digest(c).equals(d)) { ctx.log("PRE-PREPARE invalido del primario %d (digest no coincide) s=%d", de, s); return; }
        ce.v = v; ce.d = d; ce.c = c; ce.pp = true;
        ce.p.clear(); ce.cm.clear(); ce.preparado = false; ce.comprometido = false;
        Set<Integer> previos = ce.pOtros.remove(d);
        if (previos != null) ce.p.addAll(previos);
        previos = ce.cOtros.remove(d);
        if (previos != null) ce.cm.addAll(previos);
        for (String cmd : c) asignados.add(Json.s(Json.obj(cmd), "rid"));
        ctx.difundir(Json.m("t", "P", "v", v, "s", s, "d", corromper(d)));
        ce.p.add(ctx.id());
        revisar(s, ce);
    }

    private void revisar(long s, Cert c) {
        if (!c.pp) return;
        int prepares = c.p.size() - (c.p.contains(primario(c.v)) ? 1 : 0);
        if (!c.preparado && prepares >= 2 * ctx.f()) {
            c.preparado = true;
            ctx.difundir(Json.m("t", "C", "v", c.v, "s", s, "d", corromper(c.d)));
            c.cm.add(ctx.id());
        }
        if (c.preparado && !c.comprometido && c.cm.size() >= quorum()) {
            c.comprometido = true;
            ejecutarListos();
        }
    }

    private void ejecutarListos() {
        while (true) {
            Cert c = certs.get(ejecutado + 1);
            if (c == null || !c.comprometido) break;
            ejecutar(ejecutado + 1, c.d, c.c, true);
        }
    }

    private void ejecutar(long s, String d, List<String> c, boolean persistir) {
        if (s != ejecutado + 1) return;
        ejecutado = s;
        cadena = Util.sha256(cadena, d.getBytes(Util.UTF8));
        ejecutados.put(s, new Object[]{d, c});
        if (persistir) alm.agregar(Json.str(Json.m("s", s, "d", d, "c", c)));
        for (String cmd : c) {
            try {
                String rid = Json.s(Json.obj(cmd), "rid");
                pendientes.remove(rid);
                asignados.add(rid);
            } catch (RuntimeException e) { /* comando sin rid */ }
        }
        ultimoProgreso = ctx.ahora();
        if (siguienteSeq <= s) siguienteSeq = s + 1;
        ctx.entregar("s" + s, c);
        if (s % K_CHECKPOINT == 0) {
            String h = Util.hex(cadena, 16);
            ctx.difundir(Json.m("t", "CK", "s", s, "h", ctx.bizantino() ? "x" + h : h));
            alCheckpoint(ctx.id(), s, h);
        }
    }

    // ------------------------------------------------------------ checkpoints
    private void alCheckpoint(int de, long s, String h) {
        if (s <= estable) return;
        if (s > maxSeqVisto && s <= ejecutado + 4L * VENTANA) maxSeqVisto = s;
        Map<String, Set<Integer>> m = checkpoints.get(s);
        if (m == null) { m = new HashMap<String, Set<Integer>>(); checkpoints.put(s, m); }
        agregarVoto(m, h, de);
        if (m.get(h).size() >= quorum() && s <= ejecutado) {
            estable = s;
            certs.headMap(s, true).clear();
            for (Iterator<Long> it = checkpoints.keySet().iterator(); it.hasNext(); ) if (it.next() <= s) it.remove();
            // el log ejecutado se conserva para la transferencia de estado a replicas reiniciadas
        }
    }

    // ------------------------------------------------------------ cambio de vista
    private void iniciarCambio(long nv) {
        if (enCambio && nv <= vistaObjetivo) return;
        enCambio = true;
        vistaObjetivo = nv;
        inicioCambio = ctx.ahora();
        List<Map<String, Object>> p = new ArrayList<Map<String, Object>>();
        for (Map.Entry<Long, Cert> e : certs.tailMap(estable, false).entrySet()) {
            Cert c = e.getValue();
            if (c.preparado) p.add(Json.m("s", e.getKey(), "v", c.v, "d", c.d, "c", c.c));
        }
        ctx.log("inicia CAMBIO DE VISTA -> %d (primario sera %d)", nv, primario(nv));
        Map<String, Object> vc = Json.m("t", "VC", "v", nv, "ck", estable, "ej", ejecutado, "P", p);
        ctx.difundir(vc);
        alCambioVista(ctx.id(), vc);
    }

    private void alCambioVista(int de, Map<String, Object> m) {
        long nv = Json.l(m, "v");
        if (nv <= vista) return;
        Map<Integer, Map<String, Object>> vs = cambios.get(nv);
        if (vs == null) { vs = new HashMap<Integer, Map<String, Object>>(); cambios.put(nv, vs); }
        vs.put(de, m);
        // regla de vivacidad: si f+1 replicas piden una vista mayor, unirse
        if (!enCambio || vistaObjetivo < nv) {
            int mayores = 0;
            for (Map.Entry<Long, Map<Integer, Map<String, Object>>> e : cambios.entrySet()) if (e.getKey() > vista) mayores += e.getValue().size();
            if (vs.size() >= ctx.f() + 1 || mayores >= ctx.f() + 1) iniciarCambio(nv);
        }
        if (primario(nv) == ctx.id() && vs.size() >= quorum() && vista < nv) {
            long minS = 0, maxS = 0;
            Map<Long, Map<String, Object>> mejor = new HashMap<Long, Map<String, Object>>();
            for (Map<String, Object> x : vs.values()) {
                minS = Math.max(minS, Json.l(x, "ck"));
                for (Object o : Json.lista(x, "P")) {
                    Map<String, Object> pc = Json.mapa(o);
                    long s = Json.l(pc, "s");
                    maxS = Math.max(maxS, s);
                    Map<String, Object> prev = mejor.get(s);
                    if (prev == null || Json.l(pc, "v") > Json.l(prev, "v")) mejor.put(s, pc);
                }
            }
            maxS = Math.max(maxS, minS);
            List<Map<String, Object>> o = new ArrayList<Map<String, Object>>();
            for (long s = minS + 1; s <= maxS; s++) {
                Map<String, Object> pc = mejor.get(s);
                List<String> c = pc == null ? new ArrayList<String>() : Json.cadenas(pc, "c");
                o.add(Json.m("s", s, "d", Util.digest(c), "c", c));
            }
            Map<String, Object> nvMsg = Json.m("t", "NV", "v", nv, "O", o, "ck", minS);
            ctx.log("*** NUEVO PRIMARIO de la vista %d (re-propone %d secuencias) ***", nv, o.size());
            ctx.difundir(nvMsg);
            alNuevaVista(ctx.id(), nvMsg);
        }
    }

    private void alNuevaVista(int de, Map<String, Object> m) {
        long nv = Json.l(m, "v");
        if (nv <= vista || de != primario(nv)) return;
        vista = nv;
        enCambio = false;
        ultimoProgreso = ctx.ahora();
        for (Iterator<Long> it = cambios.keySet().iterator(); it.hasNext(); ) if (it.next() <= nv) it.remove();
        // descartar certificados no ejecutados de vistas anteriores
        for (Iterator<Map.Entry<Long, Cert>> it = certs.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Long, Cert> e = it.next();
            if (e.getKey() > ejecutado) it.remove();
        }
        asignados.clear();
        for (Object[] x : ejecutados.tailMap(Math.max(0, ejecutado - 4L * VENTANA), true).values()) {
            for (Object cmd : (List<?>) x[1]) {
                try { asignados.add(Json.s(Json.obj((String) cmd), "rid")); } catch (RuntimeException e) { /* nada */ }
            }
        }
        long maxS = Json.l(m, "ck");
        ctx.log("entra a la VISTA %d (primario %d)", nv, primario(nv));
        for (Object o : Json.lista(m, "O")) {
            Map<String, Object> pp = Json.mapa(o);
            long s = Json.l(pp, "s");
            maxS = Math.max(maxS, s);
            if (s <= estable) continue;
            if (soyPrimario()) {
                Cert c = cert(s);
                c.v = nv; c.d = Json.s(pp, "d"); c.c = Json.cadenas(pp, "c"); c.pp = true;
                for (String cmd : c.c) asignados.add(Json.s(Json.obj(cmd), "rid"));
            } else alPrePrepare(de, nv, s, Json.s(pp, "d"), Json.cadenas(pp, "c"));
        }
        siguienteSeq = Math.max(maxS, ejecutado) + 1;
        if (Json.l(m, "ck") > ejecutado) maxSeqVisto = Math.max(maxSeqVisto, Json.l(m, "ck"));
    }

    // ------------------------------------------------------------ transferencia de estado
    private void alPedidoSync(int de, long d) {
        List<Map<String, Object>> l = new ArrayList<Map<String, Object>>();
        for (Map.Entry<Long, Object[]> e : ejecutados.tailMap(d, true).entrySet()) {
            if (l.size() >= 64) break;
            l.add(Json.m("s", e.getKey(), "d", corromper((String) e.getValue()[0]), "c", e.getValue()[1]));
        }
        if (enCambio) l.clear(); // durante un cambio de vista no se reporta una vista estable
        else ctx.enviar(de, Json.m("t", "SR", "l", l, "v", vista, "ej", ejecutado));
    }

    private void alRespuestaSync(int de, Map<String, Object> m) {
        long vr = Json.l(m, "v");
        if (vr > vista || (vr == vista && enCambio)) {
            // aprender la vista vigente si f+1 replicas la reportan (replica atrasada o en un
            // cambio de vista que el resto no apoyo)
            Set<Integer> x = vistasReportadas.get(vr);
            if (x == null) { x = new HashSet<Integer>(); vistasReportadas.put(vr, x); }
            x.add(de);
            if (x.size() >= ctx.f() + 1) {
                ctx.log("adopta la vista %d por transferencia de estado", vr);
                if (vr > vista) certs.tailMap(ejecutado, false).clear();
                vista = vr;
                enCambio = false;
                ultimoProgreso = ctx.ahora();
                vistasReportadas.clear();
            }
        }
        maxSeqVisto = Math.max(maxSeqVisto, Json.l(m, "ej"));
        for (Object o : Json.lista(m, "l")) {
            Map<String, Object> e = Json.mapa(o);
            long s = Json.l(e, "s");
            if (s <= ejecutado) continue;
            List<String> c = Json.cadenas(e, "c");
            String d = Json.s(e, "d");
            if (!Util.digest(c).equals(d)) continue; // respuesta corrupta
            Map<String, Set<Integer>> vs = votosSync.get(s);
            if (vs == null) { vs = new HashMap<String, Set<Integer>>(); votosSync.put(s, vs); }
            agregarVoto(vs, d, de);
            valoresSync.put(s + ":" + d, c);
        }
        boolean avanzo = false;
        while (true) {
            Map<String, Set<Integer>> vs = votosSync.get(ejecutado + 1);
            if (vs == null) break;
            String ok = null;
            for (Map.Entry<String, Set<Integer>> e : vs.entrySet()) if (e.getValue().size() >= ctx.f() + 1) ok = e.getKey();
            if (ok == null) break;
            long s = ejecutado + 1;
            ejecutar(s, ok, valoresSync.get(s + ":" + ok), true);
            votosSync.remove(s);
            avanzo = true;
        }
        if (avanzo) {
            for (Iterator<String> it = valoresSync.keySet().iterator(); it.hasNext(); ) {
                if (Long.parseLong(it.next().split(":")[0]) <= ejecutado) it.remove();
            }
            ctx.log("transferencia de estado: ejecutado hasta s=%d", ejecutado);
            if (ejecutado < maxSeqVisto) { ultimaSync = ctx.ahora(); ctx.difundir(Json.m("t", "SQ", "d", ejecutado + 1)); }
            ejecutarListos();
        }
    }

    @Override
    public Map<String, Object> estado() {
        return Json.m("rol", enCambio ? "CAMBIO-VISTA" : soyPrimario() ? "PRIMARIO" : "REPLICA", "lider", primario(vista),
                "termino", vista, "log", siguienteSeq - 1, "commit", ejecutado, "pendientes", pendientes.size(),
                "bizantino", ctx.bizantino());
    }
}
