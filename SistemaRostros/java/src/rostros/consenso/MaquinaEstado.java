package rostros.consenso;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import rostros.comun.Json;
import rostros.comun.Util;

/**
 * Maquina de estado replicada: el registro de rostros detectados.
 * Cada nodo aplica los mismos comandos en el mismo orden, por lo que todos llegan al
 * mismo estado y al mismo "hash de estado" (cadena SHA-256 sobre los comandos aplicados).
 * Este hash permite verificar el consenso entre nodos Java y Python.
 *
 * Comandos (JSON en texto):
 *  {"op":"DETECCION","rid":..,"camara":..,"servidor":..,"ts":..,"personas":[..],"cajas":[[x,y,w,h]..],
 *   "conf":[..],"img":"<jpeg base64>","rostros":["<jpeg base64>",..]}
 *  {"op":"MANUAL","rid":..,"texto":..,"autor":..,"ts":..}
 *  {"op":"BENCH","rid":..}
 */
public class MaquinaEstado {
    public static final int CAPACIDAD_DEDUP = 200000;

    private final File dirImagenes;
    private final boolean monitor;
    private final String etiqueta;
    private byte[] hash = new byte[32];
    private long aplicados = 0;
    private long benchs = 0;
    private final List<Map<String, Object>> registros = new ArrayList<Map<String, Object>>();
    private final LinkedHashMap<String, Long> vistos = new LinkedHashMap<String, Long>() {
        protected boolean removeEldestEntry(Map.Entry<String, Long> e) { return size() > CAPACIDAD_DEDUP; }
    };

    public MaquinaEstado(File dir, boolean monitor, String etiqueta) {
        this.dirImagenes = dir == null ? null : new File(dir, "imagenes");
        if (dirImagenes != null) dirImagenes.mkdirs();
        this.monitor = monitor;
        this.etiqueta = etiqueta;
    }

    public static class Resultado {
        public final String rid;
        public final long pos;
        Resultado(String rid, long pos) { this.rid = rid; this.pos = pos; }
    }

    /** Aplica un comando confirmado por el consenso. Devuelve rid y posicion. */
    public synchronized Resultado aplicar(String cmd) {
        aplicados++;
        hash = Util.sha256(hash, cmd.getBytes(Util.UTF8));
        Map<String, Object> c;
        try { c = Json.obj(cmd); } catch (RuntimeException e) { return new Resultado(null, aplicados); }
        String rid = Json.s(c, "rid");
        if (rid != null) {
            Long previo = vistos.get(rid);
            if (previo != null) return new Resultado(rid, previo); // duplicado (reintento del cliente)
            vistos.put(rid, aplicados);
        }
        String op = Json.s(c, "op");
        if ("BENCH".equals(op)) { benchs++; return new Resultado(rid, aplicados); }
        Map<String, Object> r = new LinkedHashMap<String, Object>();
        r.put("pos", aplicados);
        r.put("rid", rid);
        r.put("op", op);
        r.put("ts", c.get("ts"));
        if ("DETECCION".equals(op)) {
            String base = Util.nombreSeguro(rid);
            r.put("camara", c.get("camara"));
            r.put("servidor", c.get("servidor"));
            r.put("personas", c.get("personas"));
            r.put("cajas", c.get("cajas"));
            r.put("conf", c.get("conf"));
            r.put("ancho", c.get("ancho"));
            r.put("alto", c.get("alto"));
            String img = Json.s(c, "img");
            if (img != null) { guardar(base + "_cuadro.jpg", img); r.put("img", base + "_cuadro.jpg"); }
            List<String> rostros = new ArrayList<String>();
            int k = 0;
            for (String b : Json.cadenas(c, "rostros")) {
                String nom = base + "_rostro" + (k++) + ".jpg";
                guardar(nom, b);
                rostros.add(nom);
            }
            r.put("rostros", rostros);
            if (monitor) Util.log("%s[REGISTRO #%d] %s | camara=%s | %s | servidor=%s", etiqueta, aplicados,
                    Util.fecha(Json.l(c, "ts")), c.get("camara"), c.get("personas"), c.get("servidor"));
        } else if ("MANUAL".equals(op)) {
            r.put("texto", c.get("texto"));
            r.put("autor", c.get("autor"));
            r.put("camara", c.get("camara"));
            r.put("personas", c.get("personas"));
            if (monitor) Util.log("%s[REGISTRO MANUAL #%d] %s | autor=%s | %s", etiqueta, aplicados,
                    Util.fecha(Json.l(c, "ts")), c.get("autor"), c.get("texto"));
        } else {
            return new Resultado(rid, aplicados);
        }
        registros.add(r);
        return new Resultado(rid, aplicados);
    }

    private void guardar(String nombre, String b64) {
        if (dirImagenes == null) return;
        try { Util.escribirArchivo(new File(dirImagenes, nombre), Util.deB64(b64)); }
        catch (Exception e) { Util.log("no se pudo guardar imagen %s: %s", nombre, e.getMessage()); }
    }

    public synchronized List<Map<String, Object>> listar(long desde, int max) {
        List<Map<String, Object>> r = new ArrayList<Map<String, Object>>();
        // busqueda binaria del primer registro con pos > desde
        int lo = 0, hi = registros.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (Json.l(registros.get(mid), "pos") <= desde) lo = mid + 1; else hi = mid;
        }
        for (int k = lo; k < registros.size() && r.size() < max; k++) r.add(registros.get(k));
        return r;
    }

    public byte[] imagen(String nombre) {
        if (dirImagenes == null) return null;
        File f = new File(dirImagenes, Util.nombreSeguro(nombre));
        try { return f.exists() ? Util.leerArchivo(f) : null; } catch (Exception e) { return null; }
    }

    /** Posicion en que se aplico un rid (si ya fue aplicado y sigue en la ventana de duplicados). */
    public synchronized Long posicionDe(String rid) { return vistos.get(rid); }

    public synchronized long aplicados() { return aplicados; }
    public synchronized long benchs() { return benchs; }
    public synchronized int totalRegistros() { return registros.size(); }
    public synchronized String hash() { return Util.hex(hash, 8); }
}
