package rostros.vigilante;

import java.io.InputStream;

import rostros.comun.Util;

/** Carga la interfaz web del vigilante (recurso vigilante.html junto a las clases). */
final class PaginaVigilante {
    static final String HTML = cargar();

    private PaginaVigilante() {}

    private static String cargar() {
        try {
            InputStream in = PaginaVigilante.class.getResourceAsStream("vigilante.html");
            if (in == null) return "<h1>Falta vigilante.html (ejecute el script de compilacion)</h1>";
            try { return new String(Util.leerTodo(in), Util.UTF8); } finally { in.close(); }
        } catch (Exception e) {
            return "<h1>Error cargando la interfaz: " + e + "</h1>";
        }
    }
}
