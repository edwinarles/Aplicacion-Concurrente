package rostros.comun;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Mini parser/serializador JSON (solo libreria estandar).
 * Objetos -> LinkedHashMap, arreglos -> ArrayList, enteros -> Long, reales -> Double.
 * Se usa como formato de mensajes "una linea = un mensaje" sobre sockets TCP.
 */
public final class Json {
    private final String s;
    private int i;

    private Json(String s) { this.s = s; }

    // ------------------------------------------------------------ parseo
    public static Object parse(String texto) {
        Json p = new Json(texto);
        p.ws();
        Object v = p.valor();
        p.ws();
        if (p.i != p.s.length()) throw new IllegalArgumentException("JSON: basura al final en " + p.i);
        return v;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> obj(String texto) {
        Object o = parse(texto);
        if (!(o instanceof Map)) throw new IllegalArgumentException("JSON: se esperaba objeto");
        return (Map<String, Object>) o;
    }

    private void ws() {
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') i++; else break;
        }
    }

    private Object valor() {
        if (i >= s.length()) throw new IllegalArgumentException("JSON: fin inesperado");
        char c = s.charAt(i);
        switch (c) {
            case '{': return objeto();
            case '[': return arreglo();
            case '"': return cadena();
            case 't': esperar("true"); return Boolean.TRUE;
            case 'f': esperar("false"); return Boolean.FALSE;
            case 'n': esperar("null"); return null;
            default: return numero();
        }
    }

    private void esperar(String lit) {
        if (!s.startsWith(lit, i)) throw new IllegalArgumentException("JSON: se esperaba " + lit + " en " + i);
        i += lit.length();
    }

    private Map<String, Object> objeto() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        i++; ws();
        if (s.charAt(i) == '}') { i++; return m; }
        while (true) {
            ws();
            String k = cadena();
            ws();
            if (s.charAt(i) != ':') throw new IllegalArgumentException("JSON: falta ':' en " + i);
            i++; ws();
            m.put(k, valor());
            ws();
            char c = s.charAt(i++);
            if (c == '}') return m;
            if (c != ',') throw new IllegalArgumentException("JSON: falta ',' en " + i);
        }
    }

    private List<Object> arreglo() {
        List<Object> l = new ArrayList<Object>();
        i++; ws();
        if (s.charAt(i) == ']') { i++; return l; }
        while (true) {
            ws();
            l.add(valor());
            ws();
            char c = s.charAt(i++);
            if (c == ']') return l;
            if (c != ',') throw new IllegalArgumentException("JSON: falta ',' en arreglo " + i);
        }
    }

    private String cadena() {
        if (s.charAt(i) != '"') throw new IllegalArgumentException("JSON: se esperaba cadena en " + i);
        i++;
        int ini = i;
        // camino rapido: sin escapes
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '"') { String r = s.substring(ini, i); i++; return r; }
            if (c == '\\') break;
            i++;
        }
        StringBuilder sb = new StringBuilder(s.substring(ini, i));
        while (i < s.length()) {
            char c = s.charAt(i++);
            if (c == '"') return sb.toString();
            if (c == '\\') {
                char e = s.charAt(i++);
                switch (e) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case '/': sb.append('/'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u': sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16)); i += 4; break;
                    default: throw new IllegalArgumentException("JSON: escape invalido");
                }
            } else sb.append(c);
        }
        throw new IllegalArgumentException("JSON: cadena sin cerrar");
    }

    private Object numero() {
        int ini = i;
        boolean real = false;
        while (i < s.length()) {
            char c = s.charAt(i);
            if ((c >= '0' && c <= '9') || c == '-' || c == '+') i++;
            else if (c == '.' || c == 'e' || c == 'E') { real = true; i++; }
            else break;
        }
        String n = s.substring(ini, i);
        if (n.isEmpty()) throw new IllegalArgumentException("JSON: valor invalido en " + ini);
        if (real) return Double.parseDouble(n);
        try { return Long.parseLong(n); } catch (NumberFormatException ex) { return Double.parseDouble(n); }
    }

    // ------------------------------------------------------------ serializacion
    public static String str(Object o) {
        StringBuilder sb = new StringBuilder(64);
        escribir(sb, o);
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    public static void escribir(StringBuilder sb, Object o) {
        if (o == null) sb.append("null");
        else if (o instanceof String) cadena(sb, (String) o);
        else if (o instanceof Map) {
            sb.append('{');
            boolean primero = true;
            for (Map.Entry<String, Object> e : ((Map<String, Object>) o).entrySet()) {
                if (!primero) sb.append(',');
                primero = false;
                cadena(sb, e.getKey());
                sb.append(':');
                escribir(sb, e.getValue());
            }
            sb.append('}');
        } else if (o instanceof Iterable) {
            sb.append('[');
            boolean primero = true;
            for (Object x : (Iterable<Object>) o) {
                if (!primero) sb.append(',');
                primero = false;
                escribir(sb, x);
            }
            sb.append(']');
        } else if (o instanceof int[]) {
            sb.append('[');
            int[] a = (int[]) o;
            for (int k = 0; k < a.length; k++) { if (k > 0) sb.append(','); sb.append(a[k]); }
            sb.append(']');
        } else if (o instanceof Double || o instanceof Float) {
            double d = ((Number) o).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) sb.append("null");
            else if (d == Math.rint(d) && Math.abs(d) < 1e15) sb.append((long) d).append(".0");
            else sb.append(d);
        } else if (o instanceof Number || o instanceof Boolean) sb.append(o.toString());
        else cadena(sb, o.toString());
    }

    private static void cadena(StringBuilder sb, String s) {
        sb.append('"');
        for (int k = 0; k < s.length(); k++) {
            char c = s.charAt(k);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20 || c == 0x2028 || c == 0x2029) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        sb.append('"');
    }

    // ------------------------------------------------------------ ayudas
    public static Map<String, Object> m(Object... kv) {
        Map<String, Object> r = new LinkedHashMap<String, Object>();
        for (int k = 0; k + 1 < kv.length; k += 2) r.put((String) kv[k], kv[k + 1]);
        return r;
    }

    public static long l(Map<String, Object> m, String k) {
        Object o = m.get(k);
        return o == null ? 0L : ((Number) o).longValue();
    }

    public static long l(Map<String, Object> m, String k, long def) {
        Object o = m.get(k);
        return o == null ? def : ((Number) o).longValue();
    }

    public static int i(Map<String, Object> m, String k) { return (int) l(m, k); }

    public static double d(Map<String, Object> m, String k) {
        Object o = m.get(k);
        return o == null ? 0.0 : ((Number) o).doubleValue();
    }

    public static String s(Map<String, Object> m, String k) {
        Object o = m.get(k);
        return o == null ? null : o.toString();
    }

    public static boolean b(Map<String, Object> m, String k) {
        Object o = m.get(k);
        return o instanceof Boolean && (Boolean) o;
    }

    @SuppressWarnings("unchecked")
    public static List<Object> lista(Map<String, Object> m, String k) {
        Object o = m.get(k);
        return o == null ? new ArrayList<Object>() : (List<Object>) o;
    }

    @SuppressWarnings("unchecked")
    public static List<String> cadenas(Map<String, Object> m, String k) {
        List<String> r = new ArrayList<String>();
        for (Object o : lista(m, k)) r.add(o == null ? null : o.toString());
        return r;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> mapa(Object o) { return (Map<String, Object>) o; }
}
