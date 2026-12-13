package rostros.camara;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.util.Base64;

import rostros.comun.Util;

/**
 * Cliente de camara IP escrito sobre java.net.Socket (sin librerias HTTP).
 * Soporta flujos MJPEG (multipart/x-mixed-replace), que es lo que entregan las camaras IP
 * y apps como "IP Webcam" del celular, y tambien URLs de foto fija (image/jpeg), que se
 * consultan periodicamente. Reconecta automaticamente si la camara se cae.
 */
public class LectorMjpeg implements Runnable {
    public interface Receptor { void cuadro(byte[] jpeg); }

    private final String url;
    private final Receptor receptor;
    private volatile boolean activo = true;
    private volatile Socket socket;
    public volatile boolean conectado;
    public volatile long cuadros;

    public LectorMjpeg(String url, Receptor receptor) {
        this.url = url;
        this.receptor = receptor;
    }

    public void detener() {
        activo = false;
        try { if (socket != null) socket.close(); } catch (IOException e) { /* nada */ }
    }

    public void run() {
        while (activo) {
            try {
                leer();
            } catch (Exception e) {
                if (activo) Util.log("[camara] %s: %s (reintento en 2 s)", url, e.getMessage());
            } finally {
                conectado = false;
            }
            Util.dormir(2000);
        }
    }

    private void leer() throws IOException {
        URI u = URI.create(url);
        String host = u.getHost();
        int puerto = u.getPort() > 0 ? u.getPort() : 80;
        String ruta = (u.getRawPath() == null || u.getRawPath().isEmpty() ? "/" : u.getRawPath()) + (u.getRawQuery() != null ? "?" + u.getRawQuery() : "");
        boolean foto = false;
        while (activo) {
            Socket s = new Socket();
            socket = s;
            try {
                s.connect(new InetSocketAddress(host, puerto), 3000);
                s.setSoTimeout(10000);
                OutputStream out = s.getOutputStream();
                StringBuilder req = new StringBuilder("GET " + ruta + " HTTP/1.0\r\nHost: " + host + "\r\nUser-Agent: rostros-testeo\r\n");
                if (u.getUserInfo() != null)
                    req.append("Authorization: Basic ").append(Base64.getEncoder().encodeToString(u.getUserInfo().getBytes(Util.UTF8))).append("\r\n");
                req.append("\r\n");
                out.write(req.toString().getBytes(Util.UTF8));
                out.flush();
                InputStream in = new BufferedInputStream(s.getInputStream(), 1 << 16);
                String estado = linea(in);
                if (estado == null || !estado.contains(" 200")) throw new IOException("respuesta HTTP: " + estado);
                String tipo = "";
                String l;
                while ((l = linea(in)) != null && !l.isEmpty())
                    if (l.toLowerCase().startsWith("content-type:")) tipo = l.substring(13).trim().toLowerCase();
                conectado = true;
                if (tipo.startsWith("multipart")) {
                    flujo(in);
                    return;
                }
                // foto fija: leer completa, entregar y volver a pedir
                foto = true;
                byte[] jpeg = Util.leerTodo(in);
                if (jpeg.length > 0) { cuadros++; receptor.cuadro(jpeg); }
            } finally {
                s.close();
            }
            if (foto) Util.dormir(100);
        }
    }

    /** Extrae cada JPEG del flujo buscando los marcadores SOI (FFD8) y EOI (FFD9). */
    private void flujo(InputStream in) throws IOException {
        ByteArrayOutputStream actual = new ByteArrayOutputStream(1 << 17);
        boolean dentro = false;
        int previo = -1, b;
        while (activo && (b = in.read()) >= 0) {
            if (!dentro) {
                if (previo == 0xFF && b == 0xD8) {
                    dentro = true;
                    actual.reset();
                    actual.write(0xFF);
                    actual.write(0xD8);
                    previo = -1;
                    continue;
                }
            } else {
                actual.write(b);
                if (previo == 0xFF && b == 0xD9) {
                    dentro = false;
                    cuadros++;
                    receptor.cuadro(actual.toByteArray());
                    previo = -1;
                    continue;
                }
                if (actual.size() > 20 * 1024 * 1024) { dentro = false; actual.reset(); }
            }
            previo = b;
        }
    }

    private static String linea(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0 && c != '\n') if (c != '\r') b.write(c);
        if (c < 0 && b.size() == 0) return null;
        return new String(b.toByteArray(), Util.UTF8);
    }
}
