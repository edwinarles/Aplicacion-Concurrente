package rostros.entrenamiento;

import java.awt.image.BufferedImage;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import rostros.camara.LectorMjpeg;
import rostros.comun.Conexion;
import rostros.comun.Json;
import rostros.comun.Util;
import rostros.vision.DetectorHaar;
import rostros.vision.Imagen;
import rostros.vision.Reconocedor;

/**
 * Agrega una persona nueva al sistema y dispara el re-entrenamiento.
 * Las fotos pueden venir de una carpeta o capturarse desde una camara IP (MJPEG):
 * se toman N cuadros en los que se detecte exactamente un rostro.
 *
 * Uso:
 *   java rostros.entrenamiento.AgregarPersona --nombre Ana --carpeta fotos/ana [--servidor 127.0.0.1:5000]
 *   java rostros.entrenamiento.AgregarPersona --nombre Ana --camara http://192.168.1.20:8080/video --fotos 20
 */
public class AgregarPersona {
    public static void main(String[] args) throws Exception {
        Map<String, List<String>> a = Util.args(args);
        String nombre = Util.arg(a, "nombre", null);
        if (nombre == null) { System.out.println("Falta --nombre"); return; }
        String[] srv = Util.arg(a, "servidor", "127.0.0.1:5000").split(":");
        List<String> imgs = new ArrayList<String>();
        if (a.containsKey("carpeta")) {
            File[] fs = new File(Util.arg(a, "carpeta", ".")).listFiles();
            if (fs == null) { System.out.println("carpeta inexistente"); return; }
            Arrays.sort(fs);
            for (File f : fs) if (ServidorEntrenamiento.esImagen(f)) imgs.add(Util.b64(Util.leerArchivo(f)));
        } else if (a.containsKey("camara")) {
            int n = Util.argInt(a, "fotos", 20);
            Reconocedor rec = new Reconocedor(new File(Util.arg(a, "cascada", "modelos/haarcascade_frontalface_default.xml")));
            final AtomicReference<byte[]> ultimo = new AtomicReference<byte[]>();
            LectorMjpeg l = new LectorMjpeg(Util.arg(a, "camara", null), new LectorMjpeg.Receptor() {
                public void cuadro(byte[] jpeg) { ultimo.set(jpeg); }
            });
            Util.hilo("captura", l);
            System.out.println("Mire a la camara; se tomaran " + n + " fotos con un solo rostro visible...");
            long fin = System.currentTimeMillis() + 120000;
            while (imgs.size() < n && System.currentTimeMillis() < fin) {
                byte[] j = ultimo.getAndSet(null);
                if (j == null) { Util.dormir(50); continue; }
                BufferedImage b = Imagen.leer(j);
                List<DetectorHaar.Rect> rs = rec.detectar(b);
                if (rs.size() != 1) continue;
                DetectorHaar.Rect r = rs.get(0);
                int m = r.w / 3;
                imgs.add(Util.b64(Imagen.jpeg(Imagen.recorteColor(b, r.x - m, r.y - m, r.w + 2 * m, r.h + 2 * m), 0.9f)));
                System.out.println("  foto " + imgs.size() + "/" + n);
                Util.dormir(300);
            }
            l.detener();
        } else { System.out.println("Indique --carpeta o --camara"); return; }
        if (imgs.isEmpty()) { System.out.println("No hay fotos para enviar"); return; }
        Conexion c = Conexion.abrir(srv[0], Integer.parseInt(srv[1]), 3000);
        Map<String, Object> r = c.pedir(Json.m("t", "AGREGAR_PERSONA", "nombre", nombre, "imagenes", imgs, "reentrenar", !a.containsKey("sin-reentrenar")));
        c.close();
        System.out.println("Respuesta del servidor de entrenamiento: " + Json.str(r));
        System.exit(0);
    }
}
