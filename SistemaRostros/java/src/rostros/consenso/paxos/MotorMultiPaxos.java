package rostros.consenso.paxos;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import rostros.comun.Json;
import rostros.consenso.Motor;

/**
 * Multi-Paxos con lider estable (grupo CFT / lider clasico).
 *
 * Boleta b = ronda*100 + idNodo (totalmente ordenada, unica por nodo).
 * Fase 1 (una sola vez por lider): PREP{b,d} -> PROM{b,acc}   (acc = valores aceptados desde la ranura d)
 * Fase 2 (por cada lote):          ACC{b,s,c,lc} -> ACD{b,s}  (mayoria de ACD => valor elegido)
 * Latido del lider: HB{b,lc}. Rechazo: NACK{b}. Puesta al dia: CU{d} -> DEC{l:[{s,c}]}.
 */
public class MotorMultiPaxos extends Motor {
    static final long HB = 100, ELECCION_MIN = 400, ELECCION_MAX = 800, REENVIO = 1000;

    static class Ranura {
        long b;              // boleta con la que se acepto
        List<String> c;      // valor (lote de comandos)
        boolean elegido;
        Set<Integer> acks = new HashSet<Integer>();
        long enviado;
        Ranura(long b, List<String> c) { this.b = b; this.c = c; }
    }

    private long prometido = 0;            // mayor boleta prometida
    private long maxRonda = 0;
    private final TreeMap<Long, Ranura> ranuras = new TreeMap<Long, Ranura>();
    private long commit = 0;               // todas las ranuras <= commit estan elegidas
    private long entregado = 0;
    private boolean esLider = false, candidato = false;
    private long miBoleta = 0, siguienteRanura = 1;
    private int lider = -1;
    private long boletaLider = 0, commitLider = 0;
    private long plazo, ultimoHB, ultimaPuesta;
    private final Map<Integer, Map<String, Object>> promesas = new HashMap<Integer, Map<String, Object>>();
    private final ArrayList<String> pendientes = new ArrayList<String>();
    private Almacen alm;

    public String nombre() { return "multipaxos"; }

    @Override
    public void iniciar(Contexto c) {
        super.iniciar(c);
        alm = new Almacen(new File(c.dir(), "paxos.jsonl"), c.persistir());
        for (String l : alm.leer()) {
            Map<String, Object> m = Json.obj(l);
            if (m.containsKey("p")) prometido = Math.max(prometido, Json.l(m, "p"));
            else ranuras.put(Json.l(m, "s"), new Ranura(Json.l(m, "b"), Json.cadenas(m, "c")));
        }
        maxRonda = prometido / 100;
        if (!ranuras.isEmpty()) ctx.log("recuperado de disco: prometido=%d ranuras=%d", prometido, ranuras.size());
        reiniciarPlazo();
    }

    private void reiniciarPlazo() { plazo = ctx.ahora() + ELECCION_MIN + ctx.azar().nextInt((int) (ELECCION_MAX - ELECCION_MIN)); }

    private void prometer(long b) {
        prometido = b;
        maxRonda = Math.max(maxRonda, b / 100);
        alm.agregar(Json.str(Json.m("p", b)));
    }

    private void aceptar(long s, long b, List<String> c) {
        Ranura r = ranuras.get(s);
        if (r != null && r.elegido) return;
        if (r == null) { r = new Ranura(b, c); ranuras.put(s, r); }
        else { r.b = b; r.c = c; r.acks.clear(); }
        alm.agregar(Json.str(Json.m("s", s, "b", b, "c", c)));
    }

    // ------------------------------------------------------------ tick
    @Override
    public void alTick(long ahora) {
        if (esLider) {
            while (!pendientes.isEmpty()) {
                int k = Math.min(ctx.lote(), pendientes.size());
                proponer(siguienteRanura++, new ArrayList<String>(pendientes.subList(0, k)));
                pendientes.subList(0, k).clear();
            }
            // reenviar propuestas no elegidas (por mensajes perdidos durante reconexiones)
            for (Map.Entry<Long, Ranura> e : ranuras.tailMap(commit, false).entrySet()) {
                Ranura r = e.getValue();
                if (!r.elegido && r.b == miBoleta && ahora - r.enviado > REENVIO) {
                    r.enviado = ahora;
                    ctx.difundir(Json.m("t", "ACC", "b", miBoleta, "s", e.getKey(), "c", r.c, "lc", commit));
                }
            }
            if (ahora - ultimoHB >= HB) {
                ultimoHB = ahora;
                ctx.difundir(Json.m("t", "HB", "b", miBoleta, "lc", commit));
            }
            alm.vaciar();
        } else if (ahora >= plazo) {
            iniciarFase1();
        }
    }

    private void iniciarFase1() {
        candidato = true;
        esLider = false;
        miBoleta = (maxRonda + 1) * 100 + ctx.id();
        prometer(miBoleta);
        alm.vaciar();
        promesas.clear();
        promesas.put(ctx.id(), Json.m("acc", aceptadosDesde(commit + 1)));
        reiniciarPlazo();
        ctx.log("fase 1: PREPARE con boleta %d", miBoleta);
        ctx.difundir(Json.m("t", "PREP", "b", miBoleta, "d", commit + 1));
        if (promesas.size() >= ctx.mayoria()) serLider();
    }

    private List<Map<String, Object>> aceptadosDesde(long d) {
        List<Map<String, Object>> r = new ArrayList<Map<String, Object>>();
        for (Map.Entry<Long, Ranura> e : ranuras.tailMap(d, true).entrySet())
            r.add(Json.m("s", e.getKey(), "b", e.getValue().elegido ? Long.MAX_VALUE / 2 : e.getValue().b, "c", e.getValue().c));
        return r;
    }

    private void serLider() {
        candidato = false;
        esLider = true;
        lider = ctx.id();
        boletaLider = miBoleta;
        // valor con boleta mas alta por ranura (regla de seguridad de Paxos)
        Map<Long, Map<String, Object>> mejor = new HashMap<Long, Map<String, Object>>();
        long maxS = commit;
        for (Map<String, Object> p : promesas.values()) {
            for (Object o : Json.lista(p, "acc")) {
                Map<String, Object> a = Json.mapa(o);
                long s = Json.l(a, "s");
                maxS = Math.max(maxS, s);
                Map<String, Object> prev = mejor.get(s);
                if (prev == null || Json.l(a, "b") > Json.l(prev, "b")) mejor.put(s, a);
            }
        }
        maxS = Math.max(maxS, ranuras.isEmpty() ? 0 : ranuras.lastKey());
        ctx.log("*** ES LIDER (boleta %d), re-propone ranuras %d..%d ***", miBoleta, commit + 1, maxS);
        for (long s = commit + 1; s <= maxS; s++) {
            Ranura propia = ranuras.get(s);
            if (propia != null && propia.elegido) continue;
            Map<String, Object> v = mejor.get(s);
            proponer(s, v == null ? new ArrayList<String>() : Json.cadenas(v, "c")); // hueco -> no-op
        }
        siguienteRanura = maxS + 1;
        ultimoHB = 0;
    }

    private void proponer(long s, List<String> c) {
        aceptar(s, miBoleta, c);
        Ranura r = ranuras.get(s);
        r.acks.add(ctx.id());
        r.enviado = ctx.ahora();
        ctx.difundir(Json.m("t", "ACC", "b", miBoleta, "s", s, "c", c, "lc", commit));
        verificarElegido(s, r);
    }

    private void verificarElegido(long s, Ranura r) {
        if (!r.elegido && r.acks.size() >= ctx.mayoria()) {
            r.elegido = true;
            while (ranuras.containsKey(commit + 1) && ranuras.get(commit + 1).elegido) commit++;
            entregar();
        }
    }

    private void entregar() {
        while (entregado < commit) {
            entregado++;
            ctx.entregar("p" + entregado, ranuras.get(entregado).c);
        }
    }

    /** Como seguidor: aprende que todo lo <= lc fue elegido por el lider de boleta b. */
    private void aprenderCommit(int de, long b, long lc) {
        commitLider = Math.max(commitLider, lc);
        boolean falta = false;
        while (commit < lc) {
            Ranura r = ranuras.get(commit + 1);
            if (r != null && (r.elegido || r.b == b)) { r.elegido = true; commit++; }
            else { falta = true; break; }
        }
        entregar();
        long ahora = ctx.ahora();
        if (falta && ahora - ultimaPuesta > 200) {
            ultimaPuesta = ahora;
            ctx.enviar(de, Json.m("t", "CU", "d", commit + 1));
        }
    }

    // ------------------------------------------------------------ mensajes
    @Override
    public void alMensaje(int de, Map<String, Object> m) {
        String t = Json.s(m, "t");
        long b = Json.l(m, "b");
        if ("PREP".equals(t)) {
            if (b > prometido) {
                if (esLider || candidato) ctx.log("cede ante boleta %d", b);
                esLider = false; candidato = false;
                prometer(b);
                alm.vaciar();
                reiniciarPlazo();
                ctx.enviar(de, Json.m("t", "PROM", "b", b, "acc", aceptadosDesde(Json.l(m, "d"))));
            } else ctx.enviar(de, Json.m("t", "NACK", "b", prometido));
        } else if ("PROM".equals(t)) {
            if (candidato && b == miBoleta) {
                promesas.put(de, m);
                if (promesas.size() >= ctx.mayoria()) serLider();
            }
        } else if ("NACK".equals(t)) {
            maxRonda = Math.max(maxRonda, b / 100);
            if ((esLider || candidato) && b > miBoleta) {
                ctx.log("boleta %d superada por %d", miBoleta, b);
                esLider = false; candidato = false;
                pendientes.clear();
                reiniciarPlazo();
            }
        } else if ("ACC".equals(t)) {
            if (b >= prometido) {
                if (b > prometido) prometer(b);
                if (esLider && b > miBoleta) { esLider = false; pendientes.clear(); }
                seguir(de, b);
                long s = Json.l(m, "s");
                aceptar(s, b, Json.cadenas(m, "c"));
                alm.vaciar();
                ctx.enviar(de, Json.m("t", "ACD", "b", b, "s", s));
                aprenderCommit(de, b, Json.l(m, "lc"));
            } else ctx.enviar(de, Json.m("t", "NACK", "b", prometido));
        } else if ("ACD".equals(t)) {
            if (esLider && b == miBoleta) {
                long s = Json.l(m, "s");
                Ranura r = ranuras.get(s);
                if (r != null && r.b == b) { r.acks.add(de); verificarElegido(s, r); }
            }
        } else if ("HB".equals(t)) {
            if (b >= prometido) {
                if (b > prometido) { prometer(b); alm.vaciar(); }
                if (esLider && b > miBoleta) { esLider = false; pendientes.clear(); }
                seguir(de, b);
                aprenderCommit(de, b, Json.l(m, "lc"));
            }
        } else if ("CU".equals(t)) {
            if (!esLider) return;
            List<Map<String, Object>> l = new ArrayList<Map<String, Object>>();
            for (long s = Json.l(m, "d"); s <= commit && l.size() < 64; s++) l.add(Json.m("s", s, "c", ranuras.get(s).c));
            ctx.enviar(de, Json.m("t", "DEC", "l", l));
        } else if ("DEC".equals(t)) {
            for (Object o : Json.lista(m, "l")) {
                Map<String, Object> d = Json.mapa(o);
                long s = Json.l(d, "s");
                Ranura r = ranuras.get(s);
                if (r == null || !r.elegido) {
                    aceptar(s, boletaLider, Json.cadenas(d, "c"));
                    ranuras.get(s).elegido = true;
                }
            }
            alm.vaciar();
            while (ranuras.containsKey(commit + 1) && ranuras.get(commit + 1).elegido) commit++;
            entregar();
            if (commit < commitLider) aprenderCommit(de, boletaLider, commitLider);
        }
    }

    private void seguir(int de, long b) {
        candidato = false;
        if (lider != de || boletaLider != b) ctx.log("lider actual: nodo %d (boleta %d)", de, b);
        lider = de;
        boletaLider = b;
        reiniciarPlazo();
    }

    @Override
    public void alSolicitud(Solicitud s) {
        if (esLider) pendientes.add(s.cmd());
        else if (lider >= 0 && lider != ctx.id()) s.redirigir(lider);
        else s.rechazar("sin lider (fase 1 en curso)");
    }

    @Override
    public Map<String, Object> estado() {
        return Json.m("rol", esLider ? "LIDER" : candidato ? "CANDIDATO" : "ACEPTADOR", "lider", lider,
                "termino", (esLider ? miBoleta : boletaLider), "log", ranuras.isEmpty() ? 0 : ranuras.lastKey(), "commit", commit);
    }
}
