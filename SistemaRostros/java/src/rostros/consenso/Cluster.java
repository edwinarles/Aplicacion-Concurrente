package rostros.consenso;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import rostros.comun.Util;

/**
 * Configuracion del cluster. Archivo de texto, una linea por nodo:
 *   id  host  puerto  [lenguaje]
 * Lineas que empiezan con # son comentarios.
 */
public class Cluster {
    public static class Info {
        public final int id;
        public final String host;
        public final int puerto;
        public final String lenguaje;
        public Info(int id, String host, int puerto, String lenguaje) {
            this.id = id; this.host = host; this.puerto = puerto; this.lenguaje = lenguaje;
        }
        public String dir() { return host + ":" + puerto; }
    }

    public final List<Info> nodos = new ArrayList<Info>();

    public static Cluster cargar(String ruta) throws IOException {
        Cluster c = new Cluster();
        String txt = new String(Util.leerArchivo(new File(ruta)), Util.UTF8);
        for (String l : txt.split("\r?\n")) {
            l = l.trim();
            if (l.isEmpty() || l.startsWith("#")) continue;
            String[] p = l.split("\\s+");
            c.nodos.add(new Info(Integer.parseInt(p[0]), p[1], Integer.parseInt(p[2]), p.length > 3 ? p[3] : "java"));
        }
        if (c.nodos.isEmpty()) throw new IOException("cluster vacio: " + ruta);
        return c;
    }

    /** Cluster local para pruebas: n nodos en 127.0.0.1 desde puertoBase. */
    public static Cluster local(int n, int puertoBase) {
        Cluster c = new Cluster();
        for (int k = 1; k <= n; k++) c.nodos.add(new Info(k, "127.0.0.1", puertoBase + k, "java"));
        return c;
    }

    public Info info(int id) {
        for (Info i : nodos) if (i.id == id) return i;
        return null;
    }

    public int n() { return nodos.size(); }
    public int mayoria() { return n() / 2 + 1; }
    public int f() { return (n() - 1) / 3; }

    public List<Integer> ids() {
        List<Integer> r = new ArrayList<Integer>();
        for (Info i : nodos) r.add(i.id);
        return r;
    }
}
