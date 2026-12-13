package rostros.camara;

import java.awt.Color;
import java.awt.Font;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Random;

import rostros.comun.ServidorHttp;
import rostros.comun.Util;
import rostros.vision.Imagen;

/**
 * Servidor de video: simula c camaras IP, cada una en su propio puerto HTTP, emitiendo MJPEG
 * (igual que una camara IP real o una app de celular). Fuentes posibles por camara:
 *   mjpeg:archivo.mjpeg   video convertido a MJPEG (p.ej. un video vertical de ~1 minuto)
 *   carpeta:dir           secuencia de imagenes (jpg/png) en orden alfabetico
 *   sintetico:dir         escena generada con fotos de personas (dir/<Persona>/*), para pruebas
 * Endpoints por camara: /video (MJPEG), /foto.jpg (cuadro actual), / (pagina de vista previa).
 *
 * Uso: java rostros.camara.ServidorVideo --camara cam1=sintetico:datos/prueba
 *        --camara cam2=mjpeg:videos/v1.mjpeg --camara cam3=carpeta:videos/frames [--puerto-base 8101] [--fps 10]
 */
public class ServidorVideo {
    static class Camara implements Runnable {
        final String nombre, fuente;
        final int puerto, fps;
        volatile byte[] cuadro;
        volatile long secuencia;
        final Object aviso = new Object();
        List<byte[]> cuadrosArchivo;
        List<File> imagenes;
        Escena escena;

        Camara(String nombre, String fuente, int puerto, int fps) throws Exception {
            this.nombre = nombre; this.fuente = fuente; this.puerto = puerto; this.fps = fps;
            int dp = fuente.indexOf(':');
            String tipo = fuente.substring(0, dp), ruta = fuente.substring(dp + 1);
            if (tipo.equals("mjpeg")) cuadrosArchivo = partirMjpeg(Util.leerArchivo(new File(ruta)));
            else if (tipo.equals("carpeta")) {
                File[] fs = new File(ruta).listFiles();
                if (fs == null) throw new IllegalArgumentException("carpeta inexistente: " + ruta);
                Arrays.sort(fs);
                imagenes = new ArrayList<File>();
                for (File f : fs) if (f.getName().toLowerCase().matches(".*\\.(jpg|jpeg|png|bmp|pgm)")) imagenes.add(f);
            } else if (tipo.equals("sintetico")) escena = new Escena(new File(ruta), nombre.hashCode());
            else throw new IllegalArgumentException("fuente desconocida: " + fuente);
        }

        public void run() {
            long periodo = 1000 / Math.max(1, fps);
            long k = 0;
            while (true) {
                long t0 = System.currentTimeMillis();
                try {
                    byte[] j;
                    if (cuadrosArchivo != null) j = cuadrosArchivo.get((int) (k % cuadrosArchivo.size()));
                    else if (imagenes != null) j = Imagen.jpeg(sello(Imagen.leer(imagenes.get((int) (k % imagenes.size())))), 0.8f);
                    else j = Imagen.jpeg(sello(escena.cuadro(k * periodo)), 0.8f);
                    cuadro = j;
                    synchronized (aviso) { secuencia++; aviso.notifyAll(); }
                } catch (Exception e) {
                    Util.log("[%s] error generando cuadro: %s", nombre, e.getMessage());
                }
                k++;
                Util.dormir(Math.max(1, periodo - (System.currentTimeMillis() - t0)));
            }
        }

        BufferedImage sello(BufferedImage b) {
            BufferedImage r = new BufferedImage(b.getWidth(), b.getHeight(), BufferedImage.TYPE_INT_RGB);
            Graphics2D g = r.createGraphics();
            g.drawImage(b, 0, 0, null);
            g.setFont(new Font("Monospaced", Font.BOLD, Math.max(11, b.getWidth() / 32)));
            String t = nombre.toUpperCase() + "  " + new SimpleDateFormat("dd/MM/yyyy HH:mm:ss").format(new Date());
            g.setColor(new Color(0, 0, 0, 140));
            g.fillRect(0, 0, g.getFontMetrics().stringWidth(t) + 12, g.getFontMetrics().getHeight() + 6);
            g.setColor(Color.WHITE);
            g.drawString(t, 6, g.getFontMetrics().getAscent() + 3);
            g.dispose();
            return r;
        }

        void servir() throws Exception {
            ServidorHttp http = new ServidorHttp(puerto);
            http.ruta("/video", new ServidorHttp.Manejador() {
                public void manejar(ServidorHttp.Peticion p, OutputStream out) throws Exception {
                    ServidorHttp.inicioMjpeg(out);
                    long visto = -1;
                    while (true) {
                        byte[] j;
                        synchronized (aviso) {
                            while (secuencia == visto) aviso.wait(2000);
                            visto = secuencia;
                            j = cuadro;
                        }
                        if (j != null) ServidorHttp.cuadroMjpeg(out, j);
                    }
                }
            });
            http.ruta("/foto.jpg", new ServidorHttp.Manejador() {
                public void manejar(ServidorHttp.Peticion p, OutputStream out) throws Exception {
                    byte[] j = cuadro;
                    if (j == null) ServidorHttp.responder(out, 404, "text/plain", "sin cuadro".getBytes(Util.UTF8));
                    else ServidorHttp.responder(out, 200, "image/jpeg", j);
                }
            });
            http.ruta("/", new ServidorHttp.Manejador() {
                public void manejar(ServidorHttp.Peticion p, OutputStream out) throws Exception {
                    ServidorHttp.html(out, "<!DOCTYPE html><html><body style='margin:0;background:#111;color:#eee;font-family:sans-serif;text-align:center'>"
                            + "<h3>Camara IP simulada: " + nombre + "</h3><img src='/video' style='max-height:90vh'></body></html>");
                }
            });
            http.iniciar();
            Util.hilo("camara-" + nombre, this);
        }
    }

    /** Divide un archivo MJPEG (JPEGs concatenados) en cuadros. */
    static List<byte[]> partirMjpeg(byte[] d) {
        List<byte[]> r = new ArrayList<byte[]>();
        int ini = -1;
        for (int i = 0; i + 1 < d.length; i++) {
            if (ini < 0 && (d[i] & 0xff) == 0xFF && (d[i + 1] & 0xff) == 0xD8) ini = i;
            else if (ini >= 0 && (d[i] & 0xff) == 0xFF && (d[i + 1] & 0xff) == 0xD9) {
                r.add(Arrays.copyOfRange(d, ini, i + 2));
                ini = -1;
                i++;
            }
        }
        if (r.isEmpty()) throw new IllegalArgumentException("el archivo no contiene cuadros JPEG");
        return r;
    }

    /**
     * Escena sintetica vertical (480x854): personas del dataset que entran y caminan frente a la
     * camara. Sirve para probar el sistema sin camaras fisicas.
     */
    static class Escena {
        final List<List<File>> personas = new ArrayList<List<File>>();
        final Random rnd;
        final int W = 480, H = 854;
        long inicioEscena = -1, duracion;
        List<double[]> actores = new ArrayList<double[]>(); // x, y, lado, vx, vy
        List<BufferedImage> caras = new ArrayList<BufferedImage>();
        Color fondo1, fondo2;

        Escena(File dir, long semilla) {
            rnd = new Random(semilla);
            File[] ds = dir.listFiles();
            if (ds != null) {
                Arrays.sort(ds);
                for (File d : ds) {
                    File[] fs = d.isDirectory() ? d.listFiles() : null;
                    if (fs == null || fs.length == 0) continue;
                    Arrays.sort(fs);
                    personas.add(Arrays.asList(fs));
                }
            }
            if (personas.isEmpty()) throw new IllegalArgumentException("no hay personas en " + dir);
        }

        BufferedImage cuadro(long t) throws Exception {
            if (inicioEscena < 0 || t - inicioEscena > duracion) nuevaEscena(t);
            BufferedImage img = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = img.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setPaint(new GradientPaint(0, 0, fondo1, 0, H, fondo2));
            g.fillRect(0, 0, W, H);
            // "pasillo": lineas de fuga y piso
            g.setColor(new Color(255, 255, 255, 40));
            g.drawLine(0, H, W / 2 - 40, H / 2);
            g.drawLine(W, H, W / 2 + 40, H / 2);
            g.fillRect(0, (int) (H * 0.62), W, 3);
            double dt = (t - inicioEscena) / 1000.0;
            for (int k = 0; k < actores.size(); k++) {
                double[] a = actores.get(k);
                double lado = a[2] * (1 + 0.03 * dt);
                int x = (int) (a[0] + a[3] * dt), y = (int) (a[1] + a[4] * dt);
                BufferedImage c = caras.get(k);
                int w = (int) lado, h = (int) (lado * c.getHeight() / (double) c.getWidth());
                g.setColor(new Color(40, 40, 60));
                g.fillRoundRect(x - w / 5, y + h - 10, w + 2 * w / 5, (int) (h * 1.6), 40, 40); // cuerpo
                g.drawImage(c, x, y, w, h, null);
            }
            g.dispose();
            // ruido de sensor
            for (int k = 0; k < 2500; k++) {
                int x = rnd.nextInt(W), y = rnd.nextInt(H);
                int c = img.getRGB(x, y), d = rnd.nextInt(30) - 15;
                int r = Math.max(0, Math.min(255, ((c >> 16) & 0xff) + d)), gg = Math.max(0, Math.min(255, ((c >> 8) & 0xff) + d)), b = Math.max(0, Math.min(255, (c & 0xff) + d));
                img.setRGB(x, y, (r << 16) | (gg << 8) | b);
            }
            return img;
        }

        void nuevaEscena(long t) throws Exception {
            inicioEscena = t;
            duracion = 4000 + rnd.nextInt(4000);
            actores.clear();
            caras.clear();
            fondo1 = new Color(90 + rnd.nextInt(60), 100 + rnd.nextInt(60), 110 + rnd.nextInt(60));
            fondo2 = fondo1.darker().darker();
            int n = rnd.nextInt(10) < 2 ? 0 : 1 + rnd.nextInt(3); // a veces no hay nadie
            List<Integer> elegidas = new ArrayList<Integer>();
            for (int k = 0; k < n; k++) {
                int idx;
                do { idx = rnd.nextInt(personas.size()); } while (elegidas.contains(idx) && elegidas.size() < personas.size());
                elegidas.add(idx);
                List<File> p = personas.get(idx);
                caras.add(Imagen.leer(p.get(rnd.nextInt(p.size()))));
                double lado = n == 1 ? 170 + rnd.nextInt(70) : 120 + rnd.nextInt(40);
                double x = n == 1 ? (W - lado) / 2 + rnd.nextInt(60) - 30 : 10 + k * (W - 20) / n + rnd.nextInt(10);
                double y = 120 + rnd.nextInt(260);
                actores.add(new double[]{x, y, lado, rnd.nextInt(11) - 5, rnd.nextInt(11) - 5});
            }
        }
    }

    public static void main(String[] args) throws Exception {
        Map<String, List<String>> a = Util.args(args);
        List<String> cams = Util.argLista(a, "camara");
        if (cams.isEmpty()) {
            cams = Arrays.asList("cam1=sintetico:datos/prueba", "cam2=sintetico:datos/prueba", "cam3=sintetico:datos/prueba");
            Util.log("sin --camara: se usan 3 camaras sinteticas con datos/prueba");
        }
        int base = Util.argInt(a, "puerto-base", 8101), fps = Util.argInt(a, "fps", 10);
        for (int k = 0; k < cams.size(); k++) {
            String c = cams.get(k);
            int eq = c.indexOf('=');
            Camara cam = new Camara(c.substring(0, eq), c.substring(eq + 1), base + k, fps);
            cam.servir();
            Util.log("[video] camara %s (%s) -> http://<ip>:%d/video", cam.nombre, cam.fuente, cam.puerto);
        }
        while (true) Thread.sleep(60000);
    }
}
