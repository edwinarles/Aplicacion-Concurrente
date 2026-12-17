package rostros.camara;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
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

    private static final int MAX_CUADRO = 20 * 1024 * 1024;

    /**
     * Extrae cada JPEG del flujo: busca el SOI (FFD8) y luego recorre los segmentos del JPEG.
     * No basta con cortar en el primer FFD9: las camaras de celular meten en el segmento EXIF
     * una miniatura que tiene su propio FFD8...FFD9, y cortar ahi da un JPEG con dos SOI.
     */
    private void flujo(InputStream in) throws IOException {
        ByteArrayOutputStream actual = new ByteArrayOutputStream(1 << 17);
        int previo = -1, b;
        while (activo && (b = in.read()) >= 0) {
            if (previo == 0xFF && b == 0xD8) {
                if (leerJpeg(in, actual)) {
                    cuadros++;
                    receptor.cuadro(actual.toByteArray());
                }
                previo = -1;
                continue;
            }
            previo = b;
        }
    }

    /**
     * Copia un JPEG (con el SOI ya leido) hasta su EOI. Los segmentos con longitud se copian
     * enteros sin mirar su contenido (asi la miniatura EXIF no confunde), y en los datos
     * comprimidos se ignoran FF00 y los RSTn. Devuelve false si el cuadro llega roto.
     */
    private boolean leerJpeg(InputStream in, ByteArrayOutputStream out) throws IOException {
        out.reset();
        out.write(0xFF);
        out.write(0xD8);
        int pendiente = -1; // marcador ya leido al terminar los datos comprimidos
        while (activo) {
            int m = pendiente;
            pendiente = -1;
            if (m < 0) {
                if (leerByte(in) != 0xFF) return false;
                m = leerByte(in);
            }
            while (m == 0xFF) m = leerByte(in); // bytes de relleno
            if (m == 0xD8) { // el cuadro anterior llego cortado: empieza uno nuevo aqui
                out.reset();
                out.write(0xFF);
                out.write(0xD8);
                continue;
            }
            out.write(0xFF);
            out.write(m);
            if (m == 0xD9) return true;
            if (m == 0x00) return false;
            if (m == 0x01 || (m >= 0xD0 && m <= 0xD7)) continue; // marcadores sin longitud
            int hi = leerByte(in), lo = leerByte(in);
            int largo = (hi << 8) | lo;
            if (largo < 2) return false;
            out.write(hi);
            out.write(lo);
            for (int i = 2; i < largo; i++) out.write(leerByte(in));
            if (m == 0xDA) { // SOS: datos comprimidos hasta el siguiente marcador real
                while (true) {
                    int c = leerByte(in);
                    if (c != 0xFF) { out.write(c); }
                    else {
                        int n = leerByte(in);
                        while (n == 0xFF) n = leerByte(in);
                        if (n == 0x00 || (n >= 0xD0 && n <= 0xD7)) { out.write(0xFF); out.write(n); }
                        else { pendiente = n; break; }
                    }
                    if (out.size() > MAX_CUADRO) return false;
                }
            }
            if (out.size() > MAX_CUADRO) return false;
        }
        return false;
    }

    private static int leerByte(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) throw new EOFException("la camara cerro el flujo");
        return b;
    }

    private static String linea(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0 && c != '\n') if (c != '\r') b.write(c);
        if (c < 0 && b.size() == 0) return null;
        return new String(b.toByteArray(), Util.UTF8);
    }
}
