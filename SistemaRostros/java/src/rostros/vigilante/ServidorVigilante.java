package rostros.vigilante;

import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import rostros.comun.Json;
import rostros.comun.ServidorHttp;
import rostros.comun.Util;
import rostros.consenso.ClienteConsenso;
import rostros.consenso.Cluster;

/**
 * Cliente vigilante (web, se ve en PC y en celular).
 * Lee el registro replicado desde el cluster de consenso: si el nodo que consulta se cae,
 * el ClienteConsenso pasa a otro nodo, por lo que el vigilante sigue viendo un registro
 * consistente aunque fallen nodos o servidores de testeo.
 *
 * Endpoints: /  (interfaz)  /api/registros?desde=N  /api/img/<nombre>  /api/cluster  /api/manual (POST)
 * Uso: java rostros.vigilante.ServidorVigilante --cluster config/cluster_raft.txt [--algoritmo raft] [--puerto 8080]
 */
public class ServidorVigilante {
    private final ClienteConsenso cliente;
    private final String algoritmo;
    private final Map<String, byte[]> cacheImg = new LinkedHashMap<String, byte[]>(256, 0.75f, true) {
        protected boolean removeEldestEntry(Map.Entry<String, byte[]> e) { return size() > 600; }
    };

    public ServidorVigilante(ClienteConsenso cliente, String algoritmo) {
        this.cliente = cliente;
        this.algoritmo = algoritmo;
    }

    public void iniciar(int puerto) throws Exception {
        ServidorHttp http = new ServidorHttp(puerto);
        http.ruta("/api/registros", new ServidorHttp.Manejador() {
            public void manejar(ServidorHttp.Peticion p, OutputStream out) throws Exception {
                long desde = Long.parseLong(p.param("desde", "0"));
                Map<String, Object> r = cliente.listar(desde, 300);
                if (r == null) ServidorHttp.json(out, Json.m("error", "ningun nodo del cluster responde", "items", new ArrayList<Object>()));
                else ServidorHttp.json(out, Json.m("items", r.get("items"), "nodo", r.get("nodo"), "aplicados", r.get("aplicados"), "hash", r.get("hash")));
            }
        });
        http.ruta("/api/img/", new ServidorHttp.Manejador() {
            public void manejar(ServidorHttp.Peticion p, OutputStream out) throws Exception {
                String nombre = Util.nombreSeguro(p.ruta.substring("/api/img/".length()));
                byte[] b;
                synchronized (cacheImg) { b = cacheImg.get(nombre); }
                if (b == null) {
                    b = cliente.imagen(nombre);
                    if (b != null) synchronized (cacheImg) { cacheImg.put(nombre, b); }
                }
                if (b == null) ServidorHttp.responder(out, 404, "text/plain", "no encontrada".getBytes(Util.UTF8));
                else ServidorHttp.responder(out, 200, "image/jpeg", b);
            }
        });
        http.ruta("/api/cluster", new ServidorHttp.Manejador() {
            public void manejar(ServidorHttp.Peticion p, OutputStream out) throws Exception {
                ServidorHttp.json(out, Json.m("algoritmo", algoritmo, "nodos", cliente.estados()));
            }
        });
        http.ruta("/api/manual", new ServidorHttp.Manejador() {
            public void manejar(ServidorHttp.Peticion p, OutputStream out) throws Exception {
                Map<String, Object> m = Json.obj(p.cuerpoTexto());
                String texto = Json.s(m, "texto");
                if (texto == null || texto.trim().isEmpty()) { ServidorHttp.json(out, Json.m("error", "texto vacio")); return; }
                String rid = "manual-" + UUID.randomUUID();
                List<String> personas = new ArrayList<String>();
                if (Json.s(m, "persona") != null && !Json.s(m, "persona").trim().isEmpty()) personas.add(Json.s(m, "persona").trim());
                String cmd = Json.str(Json.m("op", "MANUAL", "rid", rid, "texto", texto.trim(), "autor", Json.s(m, "autor"),
                        "camara", Json.s(m, "camara"), "personas", personas, "ts", System.currentTimeMillis()));
                long t0 = System.currentTimeMillis();
                try {
                    Long pos = cliente.someter(rid, cmd).get(30, TimeUnit.SECONDS);
                    ServidorHttp.json(out, Json.m("pos", pos, "ms", System.currentTimeMillis() - t0, "lider", cliente.lider()));
                } catch (Exception e) {
                    ServidorHttp.json(out, Json.m("error", "no se pudo registrar: " + e.getMessage()));
                }
            }
        });
        http.ruta("/", new ServidorHttp.Manejador() {
            public void manejar(ServidorHttp.Peticion p, OutputStream out) throws Exception {
                ServidorHttp.html(out, PaginaVigilante.HTML);
            }
        });
        http.iniciar();
    }

    public static void main(String[] args) throws Exception {
        Map<String, List<String>> a = Util.args(args);
        String alg = Util.arg(a, "algoritmo", "raft");
        Cluster c = Cluster.cargar(Util.arg(a, "cluster", "config/cluster_raft.txt"));
        int puerto = Util.argInt(a, "puerto", 8080);
        new ServidorVigilante(new ClienteConsenso(c, ClienteConsenso.modoPara(alg)), alg).iniciar(puerto);
        Util.log("[vigilante] cliente vigilante en http://<ip>:%d  (cluster %s, %d nodos)", puerto, alg, c.n());
        while (true) Thread.sleep(60000);
    }
}
