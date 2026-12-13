package rostros.comun;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Map;

/**
 * Conexion TCP con protocolo de lineas: cada mensaje es un objeto JSON en una linea.
 * Solo usa java.net.Socket (sin frameworks ni librerias de comunicacion).
 */
public class Conexion implements Closeable {
    private final Socket socket;
    private final BufferedReader in;
    private final OutputStream out;
    private volatile boolean cerrada;

    public Conexion(Socket s) throws IOException {
        this.socket = s;
        s.setTcpNoDelay(true);
        s.setKeepAlive(true);
        this.in = new BufferedReader(new InputStreamReader(s.getInputStream(), Util.UTF8), 1 << 16);
        this.out = new BufferedOutputStream(s.getOutputStream(), 1 << 16);
    }

    public static Conexion abrir(String host, int puerto, int timeoutMs) throws IOException {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host, puerto), timeoutMs);
        } catch (IOException e) {
            try { s.close(); } catch (IOException ignorada) { }
            throw e;
        }
        return new Conexion(s);
    }

    public void timeoutLectura(int ms) throws IOException { socket.setSoTimeout(ms); }

    /** Escribe una linea sin vaciar el buffer (para envios por lotes). */
    public synchronized void escribir(String linea) throws IOException {
        out.write(linea.getBytes(Util.UTF8));
        out.write('\n');
    }

    public synchronized void vaciar() throws IOException { out.flush(); }

    public synchronized void enviar(String linea) throws IOException {
        out.write(linea.getBytes(Util.UTF8));
        out.write('\n');
        out.flush();
    }

    public void enviar(Map<String, Object> m) throws IOException { enviar(Json.str(m)); }

    public String leerLinea() throws IOException { return in.readLine(); }

    public Map<String, Object> leer() throws IOException {
        String l = in.readLine();
        if (l == null) throw new IOException("conexion cerrada por el otro extremo");
        return Json.obj(l);
    }

    /** Peticion-respuesta sincronica. */
    public Map<String, Object> pedir(Map<String, Object> m) throws IOException {
        enviar(m);
        return leer();
    }

    public String remoto() { return String.valueOf(socket.getRemoteSocketAddress()); }

    public boolean cerrada() { return cerrada || socket.isClosed(); }

    public void close() {
        cerrada = true;
        try { socket.close(); } catch (IOException e) { /* nada */ }
    }
}
