package rostros.comun;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Servidor HTTP/1.0 minimo escrito directamente sobre ServerSocket (sin frameworks).
 * Sirve paginas, JSON e imagenes, y flujos MJPEG (multipart/x-mixed-replace).
 * Cada peticion se atiende en un hilo del pool.
 */
public class ServidorHttp {
    public static class Peticion {
        public String metodo, ruta, consulta = "";
        public Map<String, String> params = new LinkedHashMap<String, String>();
        public Map<String, String> cabeceras = new LinkedHashMap<String, String>();
        public byte[] cuerpo = new byte[0];
        public String remoto;

        public String param(String k, String def) { String v = params.get(k); return v == null ? def : v; }
        public String cuerpoTexto() { return new String(cuerpo, Util.UTF8); }
    }

    public interface Manejador { void manejar(Peticion p, OutputStream out) throws Exception; }

    private final List<String> prefijos = new ArrayList<String>();
    private final List<Manejador> manejadores = new ArrayList<Manejador>();
    private final int puerto;
    private ServerSocket ss;
    private final ExecutorService pool = Executors.newCachedThreadPool();

    public ServidorHttp(int puerto) { this.puerto = puerto; }

    public ServidorHttp ruta(String prefijo, Manejador m) {
        prefijos.add(prefijo);
        manejadores.add(m);
        return this;
    }

    public void iniciar() throws IOException {
        ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress("0.0.0.0", puerto));
        Util.hilo("http-" + puerto, new Runnable() {
            public void run() {
                while (!ss.isClosed()) {
                    try {
                        final Socket s = ss.accept();
                        pool.execute(new Runnable() { public void run() { atender(s); } });
                    } catch (IOException e) { if (!ss.isClosed()) Util.log("http: %s", e.getMessage()); }
                }
            }
        });
    }

    public void detener() {
        try { if (ss != null) ss.close(); } catch (IOException e) { /* nada */ }
        pool.shutdownNow();
    }

    private void atender(Socket s) {
        try {
            s.setSoTimeout(30000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();
            Peticion p = leerPeticion(in);
            if (p == null) return;
            p.remoto = String.valueOf(s.getRemoteSocketAddress());
            Manejador m = null;
            int mejor = -1;
            for (int k = 0; k < prefijos.size(); k++) {
                String pre = prefijos.get(k);
                if (p.ruta.startsWith(pre) && pre.length() > mejor) { mejor = pre.length(); m = manejadores.get(k); }
            }
            s.setSoTimeout(0);
            if (m == null) responder(out, 404, "text/plain; charset=utf-8", "No encontrado".getBytes(Util.UTF8));
            else {
                try { m.manejar(p, out); }
                catch (Exception e) {
                    try { responder(out, 500, "text/plain; charset=utf-8", ("Error: " + e).getBytes(Util.UTF8)); }
                    catch (IOException ignorada) { /* cliente se fue */ }
                }
            }
            out.flush();
        } catch (IOException e) {
            // cliente cerro la conexion
        } finally {
            try { s.close(); } catch (IOException e) { /* nada */ }
        }
    }

    private static String linea(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 16384) throw new IOException("linea demasiado larga");
        }
        if (c < 0 && b.size() == 0) return null;
        return new String(b.toByteArray(), Util.UTF8);
    }

    private static Peticion leerPeticion(InputStream in) throws IOException {
        String primera = linea(in);
        if (primera == null || primera.isEmpty()) return null;
        String[] partes = primera.split(" ");
        if (partes.length < 2) return null;
        Peticion p = new Peticion();
        p.metodo = partes[0];
        String uri = partes[1];
        int q = uri.indexOf('?');
        p.ruta = URLDecoder.decode(q >= 0 ? uri.substring(0, q) : uri, "UTF-8");
        if (q >= 0) {
            p.consulta = uri.substring(q + 1);
            for (String kv : p.consulta.split("&")) {
                if (kv.isEmpty()) continue;
                int e = kv.indexOf('=');
                if (e < 0) p.params.put(URLDecoder.decode(kv, "UTF-8"), "");
                else p.params.put(URLDecoder.decode(kv.substring(0, e), "UTF-8"), URLDecoder.decode(kv.substring(e + 1), "UTF-8"));
            }
        }
        String l;
        while ((l = linea(in)) != null && !l.isEmpty()) {
            int dp = l.indexOf(':');
            if (dp > 0) p.cabeceras.put(l.substring(0, dp).trim().toLowerCase(), l.substring(dp + 1).trim());
        }
        String cl = p.cabeceras.get("content-length");
        if (cl != null) {
            int n = Integer.parseInt(cl);
            if (n > 50 * 1024 * 1024) throw new IOException("cuerpo demasiado grande");
            byte[] b = new byte[n];
            int leidos = 0;
            while (leidos < n) {
                int r = in.read(b, leidos, n - leidos);
                if (r < 0) break;
                leidos += r;
            }
            p.cuerpo = b;
        }
        return p;
    }

    public static void responder(OutputStream out, int codigo, String tipo, byte[] cuerpo) throws IOException {
        String cab = "HTTP/1.0 " + codigo + " " + (codigo == 200 ? "OK" : codigo == 404 ? "Not Found" : "Error") + "\r\n"
                + "Content-Type: " + tipo + "\r\n"
                + "Content-Length: " + cuerpo.length + "\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Connection: close\r\n\r\n";
        out.write(cab.getBytes(Util.UTF8));
        out.write(cuerpo);
        out.flush();
    }

    public static void json(OutputStream out, Object o) throws IOException {
        responder(out, 200, "application/json; charset=utf-8", Json.str(o).getBytes(Util.UTF8));
    }

    public static void html(OutputStream out, String h) throws IOException {
        responder(out, 200, "text/html; charset=utf-8", h.getBytes(Util.UTF8));
    }

    /** Inicia un flujo MJPEG; luego llamar a cuadroMjpeg por cada imagen. */
    public static void inicioMjpeg(OutputStream out) throws IOException {
        out.write(("HTTP/1.0 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=cuadro\r\n"
                + "Cache-Control: no-cache\r\nConnection: close\r\n\r\n").getBytes(Util.UTF8));
        out.flush();
    }

    public static void cuadroMjpeg(OutputStream out, byte[] jpeg) throws IOException {
        out.write(("--cuadro\r\nContent-Type: image/jpeg\r\nContent-Length: " + jpeg.length + "\r\n\r\n").getBytes(Util.UTF8));
        out.write(jpeg);
        out.write("\r\n".getBytes(Util.UTF8));
        out.flush();
    }
}
