package rostros.consenso;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import rostros.comun.Conexion;
import rostros.comun.Json;
import rostros.comun.Util;
import rostros.consenso.dag.MotorNarwhalBullshark;
import rostros.consenso.paxos.MotorMultiPaxos;
import rostros.consenso.pbft.MotorPbft;
import rostros.consenso.raft.MotorRaft;

/**
 * Nodo (worker) del modulo de consenso.
 *
 * Hilos:
 *  - aceptador: recibe conexiones de pares y de clientes (un hilo lector por conexion)
 *  - bucle de eventos: unico hilo que ejecuta el motor de consenso (sin condiciones de carrera)
 *  - aplicador: aplica los comandos decididos a la maquina de estado y responde a los clientes
 *  - emisores: uno por par (en Transporte)
 *
 * Uso: java rostros.consenso.Nodo --id 1 --cluster config/cluster_raft.txt --algoritmo raft
 */
public class Nodo implements Motor.Contexto {
    public static class Opciones {
        public String algoritmo = "raft";
        public File dirDatos = new File("datos/nodos");
        public boolean monitor = true;
        public boolean persistir = true;
        public boolean bizantino = false;
        public int lote = 1000;
        public int tickMs = 5;
        public String secreto = "cc4p1-final";
    }

    private final int id;
    private final Cluster cluster;
    private final Opciones op;
    private final Motor motor;
    private final Transporte transporte;
    private final MaquinaEstado maquina;
    private final File dir;
    private final List<Integer> ids, pares;
    private final Random azar;
    private final LinkedBlockingQueue<Runnable> eventos = new LinkedBlockingQueue<Runnable>();
    private final LinkedBlockingQueue<Object[]> porAplicar = new LinkedBlockingQueue<Object[]>();
    private final ConcurrentHashMap<String, List<Espera>> pendientes = new ConcurrentHashMap<String, List<Espera>>();
    private final Set<Conexion> conexiones = Collections.newSetFromMap(new ConcurrentHashMap<Conexion, Boolean>());
    private volatile boolean activo = true;
    private volatile Map<String, Object> estadoCache = new LinkedHashMap<String, Object>();
    private volatile long unidadesEntregadas = 0;
    private ServerSocket ss;

    private static class Espera {
        final Conexion con; final long req; final long t;
        Espera(Conexion con, long req) { this.con = con; this.req = req; this.t = System.currentTimeMillis(); }
    }

    public Nodo(int id, Cluster cluster, Opciones op) {
        this.id = id;
        this.cluster = cluster;
        this.op = op;
        this.dir = new File(op.dirDatos, op.algoritmo + "-" + id);
        this.dir.mkdirs();
        this.ids = cluster.ids();
        Collections.sort(this.ids);
        this.pares = new ArrayList<Integer>(ids);
        this.pares.remove(Integer.valueOf(id));
        this.azar = new Random(System.nanoTime() ^ (id * 7919L));
        this.motor = crearMotor(op.algoritmo);
        boolean bft = motor instanceof MotorPbft || motor instanceof MotorNarwhalBullshark;
        this.transporte = new Transporte(id, cluster, bft, op.secreto);
        this.maquina = new MaquinaEstado(op.persistir ? dir : null, op.monitor, "");
    }

    public static Motor crearMotor(String alg) {
        String a = alg.toLowerCase();
        if (a.equals("raft")) return new MotorRaft();
        if (a.equals("paxos") || a.equals("multipaxos")) return new MotorMultiPaxos();
        if (a.equals("pbft")) return new MotorPbft();
        if (a.equals("narwhal") || a.equals("bullshark") || a.equals("dag")) return new MotorNarwhalBullshark();
        throw new IllegalArgumentException("algoritmo desconocido: " + alg + " (raft|paxos|pbft|narwhal)");
    }

    // ------------------------------------------------------------ Contexto para el motor
    public int id() { return id; }
    public int n() { return cluster.n(); }
    public int f() { return cluster.f(); }
    public int mayoria() { return cluster.mayoria(); }
    public List<Integer> ids() { return ids; }
    public List<Integer> pares() { return pares; }
    public void enviar(int a, Map<String, Object> m) { transporte.enviar(a, m); }
    public void difundir(Map<String, Object> m) { transporte.difundir(m); }
    public File dir() { return dir; }
    public long ahora() { return System.currentTimeMillis(); }
    public Random azar() { return azar; }
    public boolean bizantino() { return op.bizantino; }
    public int lote() { return op.lote; }
    public boolean persistir() { return op.persistir; }
    public void log(String fmt, Object... a) { if (op.monitor) Util.log("[nodo %d/%s] %s", id, motor.nombre(), String.format(fmt, a)); }

    public void entregar(String unidad, List<String> cmds) {
        unidadesEntregadas++;
        if (!cmds.isEmpty()) porAplicar.add(new Object[]{unidad, cmds});
    }

    // ------------------------------------------------------------ ciclo de vida
    public void iniciar() throws IOException {
        ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress("0.0.0.0", cluster.info(id).puerto));
        motor.iniciar(this);
        transporte.iniciar();
        Util.hilo("aceptador-" + id, new Runnable() { public void run() { aceptar(); } });
        Util.hilo("eventos-" + id, new Runnable() { public void run() { bucle(); } });
        Util.hilo("aplicador-" + id, new Runnable() { public void run() { aplicador(); } });
        log("escuchando en %s (n=%d, algoritmo=%s, persistencia=%s)", cluster.info(id).dir(), n(), op.algoritmo, op.persistir);
    }

    /** Detiene el nodo abruptamente (simula una caida). */
    public void detener() {
        activo = false;
        try { if (ss != null) ss.close(); } catch (IOException e) { /* nada */ }
        transporte.detener();
        for (Conexion c : conexiones) c.close();
        eventos.add(new Runnable() { public void run() { } });
        porAplicar.add(new Object[]{null, null});
    }

    public boolean activo() { return activo; }
    public MaquinaEstado maquina() { return maquina; }
    public Transporte transporte() { return transporte; }
    public Map<String, Object> estado() { return estadoCache; }

    private void bucle() {
        long proximo = 0, proximoAviso = System.currentTimeMillis() + 5000, proximaLimpieza = proximoAviso;
        List<Runnable> lote = new ArrayList<Runnable>();
        while (activo) {
            try {
                long ahora = System.currentTimeMillis();
                Runnable r = eventos.poll(Math.max(0, proximo - ahora), TimeUnit.MILLISECONDS);
                if (r != null) {
                    lote.clear();
                    lote.add(r);
                    eventos.drainTo(lote, 2000);
                    for (Runnable x : lote) {
                        try { x.run(); } catch (RuntimeException e) { Util.log("[nodo %d] error en evento: %s", id, e); e.printStackTrace(); }
                    }
                }
                ahora = System.currentTimeMillis();
                if (ahora >= proximo) {
                    motor.alTick(ahora);
                    proximo = ahora + op.tickMs;
                    Map<String, Object> e = new LinkedHashMap<String, Object>(motor.estado());
                    e.put("id", id);
                    e.put("algoritmo", motor.nombre());
                    e.put("lenguaje", "java");
                    e.put("aplicados", maquina.aplicados());
                    e.put("registros", maquina.totalRegistros());
                    e.put("hash", maquina.hash());
                    int con = 0;
                    for (Integer p : pares) if (transporte.conectado(p)) con++;
                    e.put("pares", con + "/" + pares.size());
                    estadoCache = e;
                    if (op.monitor && ahora >= proximoAviso) {
                        proximoAviso = ahora + 5000;
                        log("estado %s", Json.str(e));
                    }
                    if (ahora >= proximaLimpieza) { proximaLimpieza = ahora + 10000; limpiarPendientes(); }
                }
            } catch (InterruptedException e) {
                return;
            } catch (RuntimeException e) {
                Util.log("[nodo %d] error: %s", id, e);
                e.printStackTrace();
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void aplicador() {
        while (activo) {
            Object[] u;
            try { u = porAplicar.take(); } catch (InterruptedException e) { return; }
            if (u[1] == null) return;
            for (String cmd : (List<String>) u[1]) {
                MaquinaEstado.Resultado r = maquina.aplicar(cmd);
                if (r.rid == null) continue;
                List<Espera> l = pendientes.remove(r.rid);
                if (l == null) continue;
                synchronized (l) {
                    for (Espera e : l) responder(e.con, Json.m("t", "OK", "req", e.req, "rid", r.rid, "pos", r.pos, "nodo", id));
                }
            }
        }
    }

    private void limpiarPendientes() {
        long lim = System.currentTimeMillis() - 120000;
        for (Iterator<Map.Entry<String, List<Espera>>> it = pendientes.entrySet().iterator(); it.hasNext(); ) {
            List<Espera> l = it.next().getValue();
            synchronized (l) { if (l.isEmpty() || l.get(0).t < lim) it.remove(); }
        }
    }

    private void responder(Conexion c, Map<String, Object> m) {
        try { c.enviar(m); } catch (IOException e) { c.close(); }
    }

    // ------------------------------------------------------------ red
    private void aceptar() {
        while (activo) {
            try {
                final Socket s = ss.accept();
                Util.hilo("conexion-" + id, new Runnable() { public void run() { atender(s); } });
            } catch (IOException e) {
                if (activo) Util.log("[nodo %d] aceptar: %s", id, e.getMessage());
            }
        }
    }

    private void atender(Socket s) {
        Conexion con = null;
        try {
            con = new Conexion(s);
            conexiones.add(con);
            String primera = con.leerLinea();
            if (primera == null) return;
            Map<String, Object> m = Json.obj(primera);
            if ("PEER".equals(Json.s(m, "t"))) leerPar(con, Json.i(m, "id"));
            else {
                clienteMensaje(con, m);
                String l;
                while (activo && (l = con.leerLinea()) != null) clienteMensaje(con, Json.obj(l));
            }
        } catch (IOException e) {
            // conexion cerrada
        } catch (RuntimeException e) {
            if (activo) Util.log("[nodo %d] mensaje invalido: %s", id, e.getMessage());
        } finally {
            if (con != null) { conexiones.remove(con); con.close(); }
        }
    }

    private void leerPar(Conexion con, final int de) throws IOException {
        String l;
        long invalidos = 0;
        while (activo && (l = con.leerLinea()) != null) {
            String json = transporte.abrir(de, l);
            if (json == null) {
                if (++invalidos % 100 == 1) log("mensaje con firma invalida de %d (descartado)", de);
                continue;
            }
            final Map<String, Object> m = Json.obj(json);
            eventos.add(new Runnable() { public void run() { motor.alMensaje(de, m); } });
        }
    }

    private void clienteMensaje(final Conexion con, Map<String, Object> m) {
        String t = Json.s(m, "t");
        final long req = Json.l(m, "req");
        if ("SUBMIT".equals(t)) {
            final String rid = Json.s(m, "rid");
            final String cmd = Json.s(m, "cmd");
            if (rid == null || cmd == null) { responder(con, Json.m("t", "ERR", "req", req, "msg", "falta rid/cmd")); return; }
            List<Espera> nueva = new ArrayList<Espera>();
            List<Espera> l = pendientes.putIfAbsent(rid, nueva);
            if (l == null) l = nueva;
            synchronized (l) { l.add(new Espera(con, req)); }
            final List<Espera> lista = l;
            Long ya = maquina.posicionDe(rid);
            if (ya != null) { // ya estaba decidido y aplicado (reintento del cliente): responder enseguida
                synchronized (l) { l.clear(); }
                pendientes.remove(rid, l);
                responder(con, Json.m("t", "OK", "req", req, "rid", rid, "pos", ya, "nodo", id));
                return;
            }
            final Motor.Solicitud sol = new Motor.Solicitud() {
                public String rid() { return rid; }
                public String cmd() { return cmd; }
                public void redirigir(int lider) {
                    quitar();
                    Cluster.Info i = cluster.info(lider);
                    responder(con, Json.m("t", "REDIRECT", "req", req, "lider", lider, "dir", i == null ? null : i.dir()));
                }
                public void rechazar(String motivo) {
                    quitar();
                    responder(con, Json.m("t", "ERR", "req", req, "msg", motivo));
                }
                private void quitar() {
                    synchronized (lista) {
                        for (Iterator<Espera> it = lista.iterator(); it.hasNext(); ) {
                            Espera e = it.next();
                            if (e.con == con && e.req == req) it.remove();
                        }
                    }
                }
            };
            eventos.add(new Runnable() { public void run() { motor.alSolicitud(sol); } });
        } else if ("LISTAR".equals(t)) {
            long desde = Json.l(m, "desde");
            int max = (int) Json.l(m, "max", 200);
            responder(con, Json.m("t", "REGISTROS", "req", req, "nodo", id, "items", maquina.listar(desde, max),
                    "aplicados", maquina.aplicados(), "hash", maquina.hash()));
        } else if ("IMG".equals(t)) {
            byte[] b = maquina.imagen(Json.s(m, "nombre"));
            responder(con, Json.m("t", "IMG", "req", req, "b64", b == null ? null : Util.b64(b)));
        } else if ("ESTADO".equals(t)) {
            Map<String, Object> e = new LinkedHashMap<String, Object>(estadoCache);
            e.put("t", "ESTADO");
            e.put("req", req);
            responder(con, e);
        } else {
            responder(con, Json.m("t", "ERR", "req", req, "msg", "tipo desconocido: " + t));
        }
    }

    // ------------------------------------------------------------ main
    public static void main(String[] args) throws Exception {
        Map<String, List<String>> a = Util.args(args);
        if (!a.containsKey("id") || !a.containsKey("cluster")) {
            System.out.println("Uso: Nodo --id N --cluster archivo [--algoritmo raft|paxos|pbft|narwhal] [--datos dir]"
                    + " [--sin-persistencia] [--bizantino] [--silencioso] [--lote 1000]");
            return;
        }
        Opciones op = new Opciones();
        op.algoritmo = Util.arg(a, "algoritmo", "raft");
        op.dirDatos = new File(Util.arg(a, "datos", "datos/nodos"));
        op.persistir = !a.containsKey("sin-persistencia");
        op.bizantino = a.containsKey("bizantino");
        op.monitor = !a.containsKey("silencioso");
        op.lote = Util.argInt(a, "lote", 1000);
        int id = Util.argInt(a, "id", 1);
        Cluster c = Cluster.cargar(Util.arg(a, "cluster", null));
        Util.prefijo = "";
        Nodo n = new Nodo(id, c, op);
        n.iniciar();
        if (op.bizantino) n.log("*** MODO BIZANTINO: este nodo enviara mensajes corruptos ***");
        while (true) Thread.sleep(60000);
    }
}
