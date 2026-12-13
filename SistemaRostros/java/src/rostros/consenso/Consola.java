package rostros.consenso;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import rostros.comun.Json;
import rostros.comun.Util;

/**
 * Consola cliente del cluster de consenso: permite ingresar registros uno por uno
 * (se ven en el monitor de cada worker), consultar el estado de los nodos y generar carga.
 *
 * Uso: java rostros.consenso.Consola --cluster config/cluster_raft.txt [--algoritmo raft] [--autor nombre]
 * Comandos: texto libre (registra), :estado, :listar, :carga N, :salir
 */
public class Consola {
    public static void main(String[] args) throws Exception {
        Map<String, List<String>> a = Util.args(args);
        Cluster c = Cluster.cargar(Util.arg(a, "cluster", "config/cluster_raft.txt"));
        String alg = Util.arg(a, "algoritmo", "raft");
        String autor = Util.arg(a, "autor", System.getProperty("user.name"));
        ClienteConsenso cli = new ClienteConsenso(c, ClienteConsenso.modoPara(alg));
        System.out.println("Consola del cluster (" + alg + ", " + c.n() + " nodos). Escriba un texto para registrarlo.");
        System.out.println("Comandos: :estado  :listar  :carga N  :salir");
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, Util.UTF8));
        String l;
        if (a.containsKey("comando")) { ejecutar(cli, autor, Util.arg(a, "comando", ":estado")); cli.close(); System.exit(0); }
        while (true) {
            System.out.print("> ");
            System.out.flush();
            if ((l = in.readLine()) == null) break;
            l = l.trim();
            if (l.isEmpty()) continue;
            if (l.equals(":salir")) break;
            ejecutar(cli, autor, l);
        }
        cli.close();
        System.exit(0);
    }

    static void ejecutar(ClienteConsenso cli, String autor, String l) throws Exception {
        if (l.equals(":estado")) {
            for (Map<String, Object> e : cli.estados()) System.out.println("  " + Json.str(e));
        } else if (l.equals(":listar")) {
            Map<String, Object> r = cli.listar(0, 1000);
            if (r == null) { System.out.println("  ningun nodo responde"); return; }
            System.out.println("  nodo " + r.get("nodo") + " aplicados=" + r.get("aplicados") + " hash=" + r.get("hash"));
            for (Object o : Json.lista(r, "items")) {
                Map<String, Object> x = Json.mapa(o);
                System.out.println("  #" + x.get("pos") + " " + Util.fecha(Json.l(x, "ts")) + " " + x.get("op") + " "
                        + (x.get("texto") != null ? x.get("texto") : x.get("personas") + " camara=" + x.get("camara")));
            }
        } else if (l.startsWith(":carga")) {
            int n = Integer.parseInt(l.split("\\s+")[1]);
            long t0 = System.currentTimeMillis();
            CompletableFuture<?>[] fs = new CompletableFuture<?>[n];
            for (int k = 0; k < n; k++) {
                String rid = UUID.randomUUID().toString();
                fs[k] = cli.someter(rid, Json.str(Json.m("op", "BENCH", "rid", rid, "v", k)));
            }
            CompletableFuture.allOf(fs).get(120, TimeUnit.SECONDS);
            long ms = System.currentTimeMillis() - t0;
            System.out.printf("  %d transacciones confirmadas en %d ms (%.0f tx/s)%n", n, ms, n * 1000.0 / Math.max(1, ms));
        } else {
            String rid = UUID.randomUUID().toString();
            String cmd = Json.str(Json.m("op", "MANUAL", "rid", rid, "texto", l, "autor", autor, "ts", System.currentTimeMillis()));
            long t0 = System.currentTimeMillis();
            Long pos = cli.someter(rid, cmd).get(60, TimeUnit.SECONDS);
            System.out.println("  registrado en la posicion " + pos + " (" + (System.currentTimeMillis() - t0) + " ms, lider=" + cli.lider() + ")");
        }
    }
}
