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
import rostros.vision.Orientacion;
import rostros.vision.Reconocedor;

/**
 * Agrega una persona nueva al sistema y dispara el re-entrenamiento.
 * Las fotos pueden venir de una carpeta o capturarse desde una camara IP (MJPEG):
 * se toman N cuadros en los que se detecte exactamente un rostro.
 *
 * Uso:
 *   java rostros.entrenamiento.AgregarPersona --nombre Ana --carpeta fotos/ana [--servidor 127.0.0.1:5000]
 *   java rostros.entrenamiento.AgregarPersona --nombre Ana --camara http://192.168.1.20:8080/video --fotos 20
 *        [--rotar auto|90|180|270]   (si la imagen del celular llega acostada o de cabeza)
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
            // Viola-Jones da falsos positivos debiles (texturas de pared, ropa...) con pocos "vecinos";
            // una cara real se detecta en muchas ventanas superpuestas. Igual que en el servidor de testeo.
            int minVecinos = Util.argInt(a, "min-vecinos", 4);
            boolean recortar = a.containsKey("recortar"); // por defecto se envia el cuadro completo
            Orientacion orientacion = new Orientacion(rec, Util.arg(a, "rotar", "0"), minVecinos, "camara");
            System.out.println("Mire a la camara; se tomaran " + n + " fotos con un solo rostro visible...");
            long fin = System.currentTimeMillis() + 120000, aviso = System.currentTimeMillis() + 8000;
            while (imgs.size() < n && System.currentTimeMillis() < fin) {
                byte[] j = ultimo.getAndSet(null);
                if (j == null) { Util.dormir(50); continue; }
                BufferedImage b;
                List<DetectorHaar.Rect> rs = new ArrayList<DetectorHaar.Rect>();
                try {
                    BufferedImage original = Imagen.leer(j);
                    b = orientacion.aplicar(original); // se guarda la foto ya enderezada
                    for (DetectorHaar.Rect d : rec.detectar(b)) if (d.vecinos >= minVecinos) rs.add(d);
                    int maxVecinos = 0;
                    for (DetectorHaar.Rect d : rs) maxVecinos = Math.max(maxVecinos, d.vecinos);
                    orientacion.revisar(original, maxVecinos); // solo hace algo con --rotar auto
                } catch (Exception e) {
                    continue; // cuadro danado: se descarta y se espera el siguiente
                }
                if (rs.size() != 1) {
                    if (System.currentTimeMillis() > aviso) {
                        System.out.println("  (no se ve un rostro claro: mire de frente, con luz. Si la imagen de la camara"
                                + " llega girada, agregue --rotar auto o --rotar 90/180/270)");
                        aviso = System.currentTimeMillis() + 8000;
                    }
                    continue;
                }
                DetectorHaar.Rect r = rs.get(0);
                // La cara debe ocupar al menos el 20% del cuadro: es el mismo minimo que usa el
                // servidor de entrenamiento al buscar el rostro, y descarta detecciones lejanas o falsas.
                if (r.w < 0.2 * Math.min(b.getWidth(), b.getHeight())) continue;
                BufferedImage foto;
                if (recortar) {
                    int m = r.w / 3;
                    foto = Imagen.recorteColor(b, r.x - m, r.y - m, r.w + 2 * m, r.h + 2 * m);
                } else {
                    // Cuadro completo: el servidor de entrenamiento localiza el rostro por su cuenta,
                    // y la foto guardada permite revisar a simple vista que la persona si estaba ahi.
                    foto = Imagen.limitar(b, 800);
                }
                imgs.add(Util.b64(Imagen.jpeg(foto, 0.9f)));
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
