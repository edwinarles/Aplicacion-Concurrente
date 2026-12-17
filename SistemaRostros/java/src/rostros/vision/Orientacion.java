package rostros.vision;

import java.awt.image.BufferedImage;

import rostros.comun.Util;

/**
 * Giro que se aplica a los cuadros de una camara antes de detectar rostros.
 * Viola-Jones solo encuentra caras derechas, y la camara de un celular puede entregar la
 * imagen acostada o de cabeza segun como se sostenga.
 *
 * Modos: "0", "90", "180", "270" (giro fijo, sentido horario) o "auto". En auto, cuando un
 * cuadro no tiene ningun rostro confiable con el giro actual, se prueban los otros tres
 * (como maximo una vez por segundo, para no multiplicar el costo) y se adopta el primero
 * que encuentre un rostro. Si se adopta uno equivocado por un falso positivo, se corrige
 * solo en cuanto aparece la persona con el giro correcto.
 */
public class Orientacion {
    private final Reconocedor rec;
    private final int minVecinos;
    private final boolean auto;
    private final String nombre;
    private volatile int grados;
    private long proximaBusqueda;

    public Orientacion(Reconocedor rec, String modo, int minVecinos, String nombre) {
        this.rec = rec;
        this.minVecinos = minVecinos;
        this.nombre = nombre;
        this.auto = modo != null && modo.equalsIgnoreCase("auto");
        this.grados = auto || modo == null || modo.isEmpty() ? 0 : Integer.parseInt(modo.trim());
    }

    public int grados() { return grados; }
    public boolean auto() { return auto; }
    public String modo() { return auto ? "auto (" + grados + ")" : String.valueOf(grados); }

    /** Cuadro con el giro actual aplicado. */
    public BufferedImage aplicar(BufferedImage original) { return Imagen.rotar(original, grados); }

    /** Llamar con el cuadro original (sin girar) cuando no tuvo rostros confiables. */
    public void buscar(BufferedImage original) { revisar(original, 0); }

    /**
     * Llamar con el cuadro original (sin girar) y la mayor cantidad de vecinos entre los rostros
     * detectados con el giro actual (0 si no hubo ninguno). Sin rostros se prueban los otros
     * giros cada segundo; con rostros, cada 3 s, por si lo detectado son falsos positivos del
     * fondo y la cara real esta con otro giro: se cambia si otro giro da un rostro claramente
     * mas fuerte (una cara real suele reunir muchos mas vecinos que un falso positivo).
     */
    public synchronized void revisar(BufferedImage original, int vecinosActual) {
        if (!auto) return;
        long ahora = System.currentTimeMillis();
        if (ahora < proximaBusqueda) return;
        proximaBusqueda = ahora + (vecinosActual > 0 ? 3000 : 1000);
        int mejorGiro = -1, mejorVecinos = 0;
        for (int g : new int[]{90, 270, 180, 0}) {
            if (g == grados) continue;
            BufferedImage b = Imagen.rotar(original, g);
            int minLado = (int) (Math.min(b.getWidth(), b.getHeight()) * 0.1);
            for (DetectorHaar.Rect r : rec.detectar(b))
                if (r.vecinos >= minVecinos && r.w >= minLado && r.vecinos > mejorVecinos) { mejorVecinos = r.vecinos; mejorGiro = g; }
        }
        boolean cambiar = vecinosActual == 0
                ? mejorGiro >= 0
                : mejorVecinos >= vecinosActual + 4 && mejorVecinos >= vecinosActual * 1.5;
        if (cambiar) {
            Util.log("[orientacion] %s: rostro encontrado girando %d grados (%d vecinos, con el giro actual %d); se usa ese giro",
                    nombre, mejorGiro, mejorVecinos, vecinosActual);
            grados = mejorGiro;
        }
    }
}
