package rostros.consenso;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

import rostros.comun.Util;

/**
 * Motor de consenso enchufable. Todos sus metodos se ejecutan en UN solo hilo
 * (el bucle de eventos del nodo), por eso no necesitan sincronizacion interna.
 */
public abstract class Motor {
    protected Contexto ctx;

    /** Servicios que el nodo ofrece al motor. */
    public interface Contexto {
        int id();
        int n();
        int f();
        int mayoria();
        List<Integer> ids();        // todos, ordenados
        List<Integer> pares();      // todos menos yo
        void enviar(int a, Map<String, Object> m);
        void difundir(Map<String, Object> m);
        /** Entrega comandos ya decididos, en orden, a la maquina de estado. */
        void entregar(String unidad, List<String> cmds);
        File dir();
        long ahora();
        Random azar();
        void log(String fmt, Object... a);
        boolean bizantino();
        int lote();                 // maximo de comandos por lote
        boolean persistir();
    }

    /** Peticion de un cliente para agregar un comando al registro replicado. */
    public interface Solicitud {
        String rid();
        String cmd();
        void redirigir(int lider);
        void rechazar(String motivo);
    }

    public void iniciar(Contexto c) { this.ctx = c; }
    public abstract void alMensaje(int de, Map<String, Object> m);
    public abstract void alTick(long ahora);
    public abstract void alSolicitud(Solicitud s);
    public abstract Map<String, Object> estado();
    public abstract String nombre();

    /** Archivo de solo-agregar para persistir el log del protocolo. */
    public static class Almacen {
        private final File f;
        private BufferedWriter w;
        private final boolean activo;

        public Almacen(File f, boolean activo) {
            this.f = f;
            this.activo = activo;
        }

        public List<String> leer() {
            List<String> r = new ArrayList<String>();
            if (!activo || !f.exists()) return r;
            try {
                String txt = new String(Util.leerArchivo(f), Util.UTF8);
                for (String l : txt.split("\n")) if (!l.trim().isEmpty()) r.add(l);
                // si la ultima linea quedo cortada por una caida, se descarta
                if (!txt.endsWith("\n") && !r.isEmpty()) r.remove(r.size() - 1);
            } catch (IOException e) { Util.log("no se pudo leer %s: %s", f, e.getMessage()); }
            return r;
        }

        public void agregar(String linea) {
            if (!activo) return;
            try {
                if (w == null) {
                    f.getAbsoluteFile().getParentFile().mkdirs();
                    w = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(f, true), Util.UTF8), 1 << 16);
                }
                w.write(linea);
                w.write('\n');
            } catch (IOException e) { Util.log("persistencia: %s", e.getMessage()); }
        }

        public void vaciar() {
            if (w == null) return;
            try { w.flush(); } catch (IOException e) { Util.log("persistencia: %s", e.getMessage()); }
        }

        public void reescribir(List<String> lineas) {
            if (!activo) return;
            try {
                if (w != null) { w.close(); w = null; }
                StringBuilder sb = new StringBuilder();
                for (String l : lineas) sb.append(l).append('\n');
                Util.escribirArchivo(f, sb.toString().getBytes(Util.UTF8));
            } catch (IOException e) { Util.log("persistencia: %s", e.getMessage()); }
        }

        public void cerrar() {
            try { if (w != null) w.close(); } catch (IOException e) { /* nada */ }
            w = null;
        }
    }
}
