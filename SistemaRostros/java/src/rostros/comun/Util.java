package rostros.comun;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Utilidades varias: log, argumentos, hash, archivos, base64. */
public final class Util {
    public static final Charset UTF8 = Charset.forName("UTF-8");
    private static final Object LOCK = new Object();
    private static final ThreadLocal<SimpleDateFormat> HORA = new ThreadLocal<SimpleDateFormat>() {
        protected SimpleDateFormat initialValue() { return new SimpleDateFormat("HH:mm:ss.SSS"); }
    };
    public static volatile String prefijo = "";
    public static volatile boolean silencioso = false;

    private Util() {}

    public static void log(String fmt, Object... args) {
        if (silencioso) return;
        String msg = args.length == 0 ? fmt : String.format(fmt, args);
        synchronized (LOCK) {
            System.out.println(HORA.get().format(new Date()) + " " + prefijo + msg);
        }
    }

    public static String fecha(long ms) {
        return new SimpleDateFormat("dd/MM/yyyy HH:mm:ss").format(new Date(ms));
    }

    // ------------------------------------------------------------ argumentos --clave valor
    public static Map<String, List<String>> args(String[] a) {
        Map<String, List<String>> r = new LinkedHashMap<String, List<String>>();
        for (int k = 0; k < a.length; k++) {
            if (a[k].startsWith("--")) {
                String clave = a[k].substring(2);
                String val = "true";
                int eq = clave.indexOf('=');
                if (eq >= 0) { val = clave.substring(eq + 1); clave = clave.substring(0, eq); }
                else if (k + 1 < a.length && !a[k + 1].startsWith("--")) val = a[++k];
                List<String> l = r.get(clave);
                if (l == null) { l = new ArrayList<String>(); r.put(clave, l); }
                l.add(val);
            }
        }
        return r;
    }

    public static String arg(Map<String, List<String>> a, String k, String def) {
        List<String> l = a.get(k);
        return l == null || l.isEmpty() ? def : l.get(l.size() - 1);
    }

    public static int argInt(Map<String, List<String>> a, String k, int def) {
        return Integer.parseInt(arg(a, k, String.valueOf(def)));
    }

    public static double argD(Map<String, List<String>> a, String k, double def) {
        return Double.parseDouble(arg(a, k, String.valueOf(def)));
    }

    public static List<String> argLista(Map<String, List<String>> a, String k) {
        List<String> l = a.get(k);
        return l == null ? new ArrayList<String>() : l;
    }

    // ------------------------------------------------------------ hash
    public static byte[] sha256(byte[]... partes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (byte[] p : partes) md.update(p);
            return md.digest();
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    public static String hex(byte[] b, int bytes) {
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < Math.min(bytes, b.length); k++) sb.append(String.format("%02x", b[k] & 0xff));
        return sb.toString();
    }

    public static String digest(List<String> cmds) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (String c : cmds) { md.update(c.getBytes(UTF8)); md.update((byte) 0); }
            return hex(md.digest(), 16);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    public static String digest(String s) { return hex(sha256(s.getBytes(UTF8)), 16); }

    // ------------------------------------------------------------ archivos
    public static byte[] leerTodo(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        return bo.toByteArray();
    }

    public static byte[] leerArchivo(File f) throws IOException {
        FileInputStream in = new FileInputStream(f);
        try { return leerTodo(in); } finally { in.close(); }
    }

    public static void escribirArchivo(File f, byte[] datos) throws IOException {
        File p = f.getAbsoluteFile().getParentFile();
        if (p != null) p.mkdirs();
        File tmp = new File(f.getPath() + ".tmp");
        FileOutputStream out = new FileOutputStream(tmp);
        try { out.write(datos); } finally { out.close(); }
        if (f.exists() && !f.delete()) throw new IOException("no se pudo reemplazar " + f);
        if (!tmp.renameTo(f)) throw new IOException("no se pudo renombrar " + tmp);
    }

    public static String b64(byte[] b) { return Base64.getEncoder().encodeToString(b); }

    public static byte[] deB64(String s) { return Base64.getDecoder().decode(s); }

    public static void dormir(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    public static Thread hilo(String nombre, Runnable r) {
        Thread t = new Thread(r, nombre);
        t.setDaemon(true);
        t.start();
        return t;
    }

    /** Nombre de archivo seguro (evita ../ y caracteres raros). */
    public static String nombreSeguro(String s) {
        if (s == null) return "x";
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray())
            sb.append(Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == '.' ? c : '_');
        String r = sb.toString();
        while (r.startsWith(".")) r = r.substring(1);
        return r.isEmpty() ? "x" : r;
    }
}
