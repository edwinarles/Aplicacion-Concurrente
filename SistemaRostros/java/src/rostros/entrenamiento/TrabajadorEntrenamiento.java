package rostros.entrenamiento;

import java.io.File;
import java.util.List;
import java.util.Map;

import rostros.comun.Conexion;
import rostros.comun.Json;
import rostros.comun.Util;

/**
 * Trabajador remoto de entrenamiento: se conecta al coordinador, recibe su particion de fotos,
 * extrae caracteristicas (con varios hilos) y entrena epocas sobre su particion.
 * Si la conexion se pierde, reintenta.
 *
 * Uso: java rostros.entrenamiento.TrabajadorEntrenamiento --servidor 192.168.1.10:5000 [--nombre w1] [--hilos 4]
 */
public class TrabajadorEntrenamiento {
    public static void main(String[] args) throws Exception {
        Map<String, List<String>> a = Util.args(args);
        String[] srv = Util.arg(a, "servidor", "127.0.0.1:5000").split(":");
        String nombre = Util.arg(a, "nombre", "trabajador-" + (System.nanoTime() % 1000));
        int hilos = Util.argInt(a, "hilos", Runtime.getRuntime().availableProcessors());
        File cascada = new File(Util.arg(a, "cascada", "modelos/haarcascade_frontalface_default.xml"));
        Util.prefijo = "[" + nombre + "] ";
        while (true) {
            try {
                Trabajo trabajo = new Trabajo(cascada, hilos);
                Conexion con = Conexion.abrir(srv[0], Integer.parseInt(srv[1]), 3000);
                con.enviar(Json.m("t", "HOLA", "nombre", nombre, "hilos", hilos));
                con.leer();
                Util.log("conectado al coordinador %s:%s (%d hilos)", srv[0], srv[1], hilos);
                String l;
                while ((l = con.leerLinea()) != null) {
                    Map<String, Object> m = Json.obj(l);
                    String t = Json.s(m, "t");
                    long t0 = System.currentTimeMillis();
                    Map<String, Object> r;
                    try { r = trabajo.atender(m); }
                    catch (Exception e) { r = Json.m("t", "ERR", "msg", String.valueOf(e)); }
                    con.enviar(r);
                    if ("EXTRAER".equals(t)) Util.log("extraccion: %s fotos -> %s muestras (%d ms)", Json.lista(m, "fotos").size(), r.get("n"), System.currentTimeMillis() - t0);
                    else if ("EPOCA".equals(t)) Util.log("epoca sobre %s muestras, perdida=%.4f (%d ms)", r.get("n"), Json.d(r, "perdida"), System.currentTimeMillis() - t0);
                }
                Util.log("el coordinador cerro la conexion");
            } catch (Exception e) {
                Util.log("sin conexion con el coordinador (%s); reintento en 3 s", e.getMessage());
            }
            Util.dormir(3000);
        }
    }
}
