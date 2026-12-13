package rostros.consenso.raft;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import rostros.comun.Json;
import rostros.consenso.Motor;

/**
 * Raft (Ongaro & Ousterhout): eleccion de lider, replicacion de log y persistencia.
 *
 * Mensajes (identicos en la implementacion Python, para clusters mixtos):
 *   RV  {term, cand, li, lt}          solicitud de voto
 *   RVR {term, ok}                    respuesta de voto
 *   AE  {term, lider, pi, pt, e, lc}  AppendEntries (e = [{t:termino, c:[comandos]}])
 *   AER {term, ok, m, h}              respuesta (m = indice replicado, h = pista de retroceso)
 */
public class MotorRaft extends Motor {
    static final int SEGUIDOR = 0, CANDIDATO = 1, LIDER = 2;
    static final String[] ROLES = {"SEGUIDOR", "CANDIDATO", "LIDER"};
    static final long HEARTBEAT = 100, ELECCION_MIN = 400, ELECCION_MAX = 800, REINTENTO = 400;
    static final int MAX_ENTRADAS = 32;

    static class Entrada {
        final long term;
        final List<String> cmds;
        Entrada(long term, List<String> cmds) { this.term = term; this.cmds = cmds; }
        Map<String, Object> json() { return Json.m("t", term, "c", cmds); }
    }

    private long term = 0;
    private int votado = -1;
    private final ArrayList<Entrada> log = new ArrayList<Entrada>();
    private long commit = 0, aplicado = 0;
    private int rol = SEGUIDOR, lider = -1;
    private long plazo;
    private final Map<Integer, Long> siguiente = new HashMap<Integer, Long>(), replicado = new HashMap<Integer, Long>();
    private final Map<Integer, Long> enVuelo = new HashMap<Integer, Long>(), ultimoEnvio = new HashMap<Integer, Long>();
    private final Set<Integer> votos = new HashSet<Integer>();
    private final ArrayList<String> pendientes = new ArrayList<String>();
    private Almacen almLog, almEstado;

    public String nombre() { return "raft"; }

    @Override
    public void iniciar(Contexto c) {
        super.iniciar(c);
        almLog = new Almacen(new File(c.dir(), "raft-log.jsonl"), c.persistir());
        almEstado = new Almacen(new File(c.dir(), "raft-estado.txt"), c.persistir());
        for (String l : almEstado.leer()) {
            String[] p = l.trim().split(" ");
            term = Long.parseLong(p[0]);
            votado = Integer.parseInt(p[1]);
        }
        for (String l : almLog.leer()) {
            Map<String, Object> e = Json.obj(l);
            log.add(new Entrada(Json.l(e, "t"), Json.cadenas(e, "c")));
        }
        if (!log.isEmpty() || term > 0) ctx.log("recuperado de disco: termino=%d entradas=%d", term, log.size());
        reiniciarPlazo();
    }

    // ------------------------------------------------------------ utilidades
    private long ultimo() { return log.size(); }
    private long terminoEn(long i) { return i <= 0 || i > log.size() ? 0 : log.get((int) (i - 1)).term; }
    private void reiniciarPlazo() { plazo = ctx.ahora() + ELECCION_MIN + ctx.azar().nextInt((int) (ELECCION_MAX - ELECCION_MIN)); }
    private void guardarEstado() { almEstado.reescribir(Arrays.asList(term + " " + votado)); }

    private void agregar(Entrada e) {
        log.add(e);
        almLog.agregar(Json.str(e.json()));
    }

    private void bajar(long nuevoTerm) {
        if (nuevoTerm > term) { term = nuevoTerm; votado = -1; guardarEstado(); }
        if (rol != SEGUIDOR) ctx.log("paso a SEGUIDOR (termino %d)", term);
        rol = SEGUIDOR;
        pendientes.clear(); // los clientes reintentan con el nuevo lider
        reiniciarPlazo();
    }

    // ------------------------------------------------------------ tick
    @Override
    public void alTick(long ahora) {
        if (rol == LIDER) {
            while (!pendientes.isEmpty()) {
                int k = Math.min(ctx.lote(), pendientes.size());
                agregar(new Entrada(term, new ArrayList<String>(pendientes.subList(0, k))));
                pendientes.subList(0, k).clear();
            }
            almLog.vaciar();
            for (Integer p : ctx.pares()) replicar(p, ahora);
            avanzarCommit();
        } else if (ahora >= plazo) {
            iniciarEleccion();
        }
    }

    private void iniciarEleccion() {
        term++;
        rol = CANDIDATO;
        votado = ctx.id();
        lider = -1;
        guardarEstado();
        votos.clear();
        votos.add(ctx.id());
        reiniciarPlazo();
        ctx.log("inicia eleccion, termino %d", term);
        ctx.difundir(Json.m("t", "RV", "term", term, "cand", ctx.id(), "li", ultimo(), "lt", terminoEn(ultimo())));
        if (votos.size() >= ctx.mayoria()) serLider();
    }

    private void serLider() {
        rol = LIDER;
        lider = ctx.id();
        ctx.log("*** ES LIDER (termino %d) ***", term);
        for (Integer p : ctx.pares()) {
            siguiente.put(p, ultimo() + 1);
            replicado.put(p, 0L);
            enVuelo.put(p, 0L);
            ultimoEnvio.put(p, 0L);
        }
        agregar(new Entrada(term, new ArrayList<String>())); // entrada vacia para confirmar terminos previos
        almLog.vaciar();
        for (Integer p : ctx.pares()) replicar(p, ctx.ahora());
        avanzarCommit();
    }

    private void replicar(int p, long ahora) {
        long sig = siguiente.get(p);
        boolean hayNuevas = sig <= ultimo();
        long vuelo = enVuelo.get(p);
        if (vuelo != 0 && ahora - vuelo < REINTENTO) return;
        if (!hayNuevas && ahora - ultimoEnvio.get(p) < HEARTBEAT) return;
        long pi = sig - 1;
        List<Map<String, Object>> e = new ArrayList<Map<String, Object>>();
        for (long i = sig; i <= ultimo() && e.size() < MAX_ENTRADAS; i++) e.add(log.get((int) (i - 1)).json());
        ctx.enviar(p, Json.m("t", "AE", "term", term, "lider", ctx.id(), "pi", pi, "pt", terminoEn(pi), "e", e, "lc", commit));
        enVuelo.put(p, ahora);
        ultimoEnvio.put(p, ahora);
    }

    private void avanzarCommit() {
        long[] m = new long[ctx.n()];
        int k = 0;
        m[k++] = ultimo();
        for (Integer p : ctx.pares()) m[k++] = replicado.get(p);
        Arrays.sort(m);
        long n = m[ctx.n() - ctx.mayoria()]; // valor replicado en al menos una mayoria
        if (n > commit && terminoEn(n) == term) {
            commit = n;
            aplicar();
        }
    }

    private void aplicar() {
        while (aplicado < commit) {
            aplicado++;
            ctx.entregar("r" + aplicado, log.get((int) (aplicado - 1)).cmds);
        }
    }

    // ------------------------------------------------------------ mensajes
    @Override
    public void alMensaje(int de, Map<String, Object> m) {
        String t = Json.s(m, "t");
        long mt = Json.l(m, "term");
        if (mt > term) bajar(mt);
        if ("AE".equals(t)) alAppend(de, m, mt);
        else if ("AER".equals(t)) alAppendResp(de, m, mt);
        else if ("RV".equals(t)) alVoto(de, m, mt);
        else if ("RVR".equals(t)) {
            if (rol == CANDIDATO && mt == term && Json.b(m, "ok")) {
                votos.add(de);
                if (votos.size() >= ctx.mayoria()) serLider();
            }
        }
    }

    private void alVoto(int de, Map<String, Object> m, long mt) {
        long li = Json.l(m, "li"), lt = Json.l(m, "lt");
        int cand = Json.i(m, "cand");
        boolean actualizado = lt > terminoEn(ultimo()) || (lt == terminoEn(ultimo()) && li >= ultimo());
        boolean ok = mt == term && (votado == -1 || votado == cand) && actualizado;
        if (ok) {
            votado = cand;
            guardarEstado();
            reiniciarPlazo();
        }
        ctx.enviar(de, Json.m("t", "RVR", "term", term, "ok", ok));
    }

    private void alAppend(int de, Map<String, Object> m, long mt) {
        if (mt < term) {
            ctx.enviar(de, Json.m("t", "AER", "term", term, "ok", false, "m", 0, "h", 0));
            return;
        }
        if (rol != SEGUIDOR) bajar(mt);
        if (lider != de) { lider = de; ctx.log("lider actual: nodo %d (termino %d)", de, term); }
        reiniciarPlazo();
        long pi = Json.l(m, "pi"), pt = Json.l(m, "pt");
        if (pi > ultimo() || terminoEn(pi) != pt) {
            long h;
            if (pi > ultimo()) h = ultimo() + 1;
            else { // retroceder hasta el inicio del termino en conflicto
                long tc = terminoEn(pi);
                h = pi;
                while (h > 1 && terminoEn(h - 1) == tc) h--;
            }
            ctx.enviar(de, Json.m("t", "AER", "term", term, "ok", false, "m", 0, "h", h));
            return;
        }
        List<Object> e = Json.lista(m, "e");
        long idx = pi;
        boolean truncado = false;
        for (Object o : e) {
            idx++;
            Map<String, Object> en = Json.mapa(o);
            long et = Json.l(en, "t");
            if (idx <= ultimo()) {
                if (terminoEn(idx) == et) continue;
                while (log.size() >= idx) log.remove(log.size() - 1); // conflicto: truncar
                truncado = true;
            }
            Entrada nueva = new Entrada(et, Json.cadenas(en, "c"));
            if (truncado) log.add(nueva); else agregar(nueva);
        }
        if (truncado) {
            List<String> lineas = new ArrayList<String>();
            for (Entrada x : log) lineas.add(Json.str(x.json()));
            almLog.reescribir(lineas);
        }
        almLog.vaciar();
        long lc = Json.l(m, "lc");
        if (lc > commit) {
            commit = Math.min(lc, idx);
            aplicar();
        }
        ctx.enviar(de, Json.m("t", "AER", "term", term, "ok", true, "m", idx, "h", 0));
    }

    private void alAppendResp(int de, Map<String, Object> m, long mt) {
        if (rol != LIDER || mt != term || !siguiente.containsKey(de)) return;
        enVuelo.put(de, 0L);
        if (Json.b(m, "ok")) {
            long r = Json.l(m, "m");
            if (r > replicado.get(de)) replicado.put(de, r);
            siguiente.put(de, replicado.get(de) + 1);
            avanzarCommit();
        } else {
            long h = Json.l(m, "h");
            siguiente.put(de, Math.max(1, Math.min(h, siguiente.get(de) - 1)));
        }
        replicar(de, ctx.ahora());
    }

    // ------------------------------------------------------------ clientes
    @Override
    public void alSolicitud(Solicitud s) {
        if (rol == LIDER) pendientes.add(s.cmd());
        else if (lider >= 0 && lider != ctx.id()) s.redirigir(lider);
        else s.rechazar("sin lider (eleccion en curso)");
    }

    @Override
    public Map<String, Object> estado() {
        return Json.m("rol", ROLES[rol], "lider", lider, "termino", term, "log", ultimo(), "commit", commit);
    }
}
