package rostros.benchmark;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import rostros.comun.Json;

/** Genera el reporte HTML del benchmark con graficos SVG (sin librerias). */
public class Reporte {
    static final String[] METRICAS = {"tps", "p50_ms", "p99_ms", "msgs_por_tx"};
    static final String[] TITULOS = {"Rendimiento (tx/s, mayor es mejor)", "Latencia p50 (ms, menor es mejor)",
            "Latencia p99 (ms, menor es mejor)", "Mensajes por transaccion (menor es mejor)"};

    static String esc(Object o) {
        return String.valueOf(o).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    static String fmt(double v) {
        if (v >= 1000) return String.format(Locale.US, "%,.0f", v);
        if (v >= 10) return String.format(Locale.US, "%.1f", v);
        return String.format(Locale.US, "%.2f", v);
    }

    /** Escala "bonita" para el eje Y. */
    static double tope(double max) {
        if (max <= 0) return 1;
        double p = Math.pow(10, Math.floor(Math.log10(max)));
        for (double m : new double[]{1, 2, 2.5, 5, 10}) if (m * p >= max) return m * p;
        return 10 * p;
    }

    public static String html(Map<String, Object> doc) {
        List<Map<String, Object>> cargas = new ArrayList<Map<String, Object>>();
        List<Map<String, Object>> fallas = new ArrayList<Map<String, Object>>();
        Set<String> algs = new LinkedHashSet<String>();
        Set<Long> ns = new LinkedHashSet<Long>();
        for (Object o : Json.lista(doc, "resultados")) {
            Map<String, Object> r = Json.mapa(o);
            if ("falla".equals(Json.s(r, "tipo"))) fallas.add(r);
            else { cargas.add(r); algs.add(Json.s(r, "algoritmo")); ns.add(Json.l(r, "carga")); }
        }
        List<String> la = new ArrayList<String>(algs);
        List<Long> ln = new ArrayList<Long>(ns);
        StringBuilder h = new StringBuilder();
        h.append("<!DOCTYPE html><html lang=\"es\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
         .append("<title>Comparacion de algoritmos de consenso</title><style>")
         .append(".viz-root{color-scheme:light;--surface-1:#ffffff;--surface-2:#f6f6f6;--text-primary:#191919;--text-secondary:#666666;--grid:#e4e4e4;")
         .append("--series-1:#257de0;--series-2:#f47230;--series-3:#00b894;--series-4:#f2a600;}")
         .append("@media (prefers-color-scheme:dark){.viz-root{color-scheme:dark;--surface-1:#191919;--surface-2:#222;--text-primary:#efefef;--text-secondary:#9c9c9c;--grid:#333;")
         .append("--series-1:#338ced;--series-2:#e76624;--series-3:#00a888;--series-4:#d28e05;}}")
         .append("body{margin:0;font-family:system-ui,Segoe UI,Arial,sans-serif}.viz-root{background:var(--surface-1);color:var(--text-primary);padding:24px;min-height:100vh;box-sizing:border-box}")
         .append("h1{font-size:22px;margin:0 0 4px}p.sub{color:var(--text-secondary);margin:0 0 16px}")
         .append(".leyenda{display:flex;gap:18px;flex-wrap:wrap;margin:8px 0 16px;font-size:14px}.leyenda span{display:inline-flex;align-items:center;gap:6px}")
         .append(".leyenda i{width:12px;height:12px;border-radius:3px;display:inline-block}")
         .append(".grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(420px,1fr));gap:20px}")
         .append(".card{background:var(--surface-2);border-radius:10px;padding:14px}.card h2{font-size:15px;margin:0 0 8px;font-weight:600}")
         .append("svg text{fill:var(--text-secondary);font-size:11px}svg .val{fill:var(--text-primary)}")
         .append("rect.bar:hover{opacity:.8}#tip{position:fixed;pointer-events:none;background:var(--surface-1);color:var(--text-primary);border:1px solid var(--grid);")
         .append("border-radius:6px;padding:6px 9px;font-size:12px;display:none;box-shadow:0 2px 8px rgba(0,0,0,.2)}")
         .append("table{border-collapse:collapse;width:100%;font-size:13px;margin-top:8px}th,td{text-align:right;padding:5px 8px;border-bottom:1px solid var(--grid)}")
         .append("th:first-child,td:first-child{text-align:left}th{color:var(--text-secondary);font-weight:600}h3{margin:26px 0 6px;font-size:16px}")
         .append("</style></head><body><div class=\"viz-root\"><h1>Comparacion de algoritmos de consenso</h1>")
         .append("<p class=\"sub\">Generado ").append(esc(doc.get("fecha")))
         .append(" &middot; clusters reales sobre sockets TCP &middot; CFT con n=3, BFT/DAG con n=4 (f=1)</p>");
        String[] colores = {"var(--series-1)", "var(--series-2)", "var(--series-3)", "var(--series-4)"};
        h.append("<div class=\"leyenda\">");
        for (int k = 0; k < la.size(); k++)
            h.append("<span><i style=\"background:").append(colores[k % 4]).append("\"></i>").append(esc(la.get(k))).append("</span>");
        h.append("</div><div class=\"grid\">");
        for (int mi = 0; mi < METRICAS.length; mi++) {
            String met = METRICAS[mi];
            double max = 0;
            for (Map<String, Object> r : cargas) max = Math.max(max, Json.d(r, met));
            double top = tope(max);
            int W = 520, H = 260, ml = 56, mb = 34, mt = 10, mr = 8;
            int pw = W - ml - mr, ph = H - mt - mb;
            h.append("<div class=\"card\"><h2>").append(TITULOS[mi]).append("</h2><svg viewBox=\"0 0 ").append(W).append(' ').append(H)
             .append("\" width=\"100%\" role=\"img\" aria-label=\"").append(esc(TITULOS[mi])).append("\">");
            for (int g = 0; g <= 4; g++) {
                double v = top * g / 4;
                double y = mt + ph - ph * g / 4.0;
                h.append(String.format(Locale.US, "<line x1=\"%d\" x2=\"%d\" y1=\"%.1f\" y2=\"%.1f\" stroke=\"var(--grid)\"/>", ml, W - mr, y, y));
                h.append(String.format(Locale.US, "<text x=\"%d\" y=\"%.1f\" text-anchor=\"end\">%s</text>", ml - 6, y + 4, fmt(v)));
            }
            int grupos = Math.max(1, ln.size());
            double gw = pw / (double) grupos;
            double bw = Math.min(26, (gw - 16) / Math.max(1, la.size()) - 2);
            for (int gi = 0; gi < ln.size(); gi++) {
                double gx = ml + gi * gw + (gw - (bw + 2) * la.size()) / 2;
                h.append(String.format(Locale.US, "<text x=\"%.1f\" y=\"%d\" text-anchor=\"middle\">%s tx</text>", ml + gi * gw + gw / 2, H - 12, fmt(ln.get(gi))));
                for (int ai = 0; ai < la.size(); ai++) {
                    Map<String, Object> r = buscar(cargas, la.get(ai), ln.get(gi));
                    if (r == null) continue;
                    double v = Json.d(r, met);
                    double bh = Math.max(1, ph * v / top);
                    double x = gx + ai * (bw + 2), y = mt + ph - bh;
                    String tip = esc(la.get(ai)) + " &middot; " + fmt(ln.get(gi)) + " tx<br>" + esc(TITULOS[mi].replaceAll(" \\(.*", "")) + ": <b>" + fmt(v) + "</b>"
                            + (Json.b(r, "cortado") ? "<br>(cortado por tiempo)" : "");
                    // barra con extremo superior redondeado (4px) anclada a la base
                    double rr = Math.min(4, Math.min(bw / 2, bh));
                    h.append(String.format(Locale.US,
                            "<path class=\"bar\" data-tip=\"%s\" fill=\"%s\" d=\"M%.1f,%.1f V%.1f Q%.1f,%.1f %.1f,%.1f H%.1f Q%.1f,%.1f %.1f,%.1f V%.1f Z\"/>",
                            tip, colores[ai % 4], x, mt + ph * 1.0, y + rr, x, y, x + rr, y, x + bw - rr, x + bw, y, x + bw, y + rr, mt + ph * 1.0));
                }
            }
            h.append(String.format(Locale.US, "<line x1=\"%d\" x2=\"%d\" y1=\"%d\" y2=\"%d\" stroke=\"var(--text-secondary)\"/>", ml, W - mr, mt + ph, mt + ph));
            h.append("</svg></div>");
        }
        h.append("</div><h3>Tabla de resultados</h3><table><tr><th>Algoritmo</th><th>Nodos</th><th>Carga</th><th>Completadas</th><th>Tiempo (s)</th>")
         .append("<th>tx/s</th><th>Lat. media</th><th>p50</th><th>p95</th><th>p99</th><th>Msgs/tx</th><th>KB/tx</th><th>Consistente</th><th>Prediccion (s)</th></tr>");
        for (Map<String, Object> r : cargas) fila(h, r);
        h.append("</table>");
        if (!fallas.isEmpty()) {
            h.append("<h3>Tolerancia a fallos: caida del lider/primario a mitad de la carga</h3><table><tr><th>Algoritmo</th><th>Nodos</th><th>Carga</th><th>Completadas</th><th>Tiempo (s)</th>")
             .append("<th>tx/s</th><th>Lat. media</th><th>p50</th><th>p95</th><th>p99 (incluye recuperacion)</th><th>Msgs/tx</th><th>KB/tx</th><th>Consistente</th><th>Nota</th></tr>");
            for (Map<String, Object> r : fallas) fila(h, r);
            h.append("</table>");
        }
        h.append("<div id=\"tip\"></div><script>var t=document.getElementById('tip');document.querySelectorAll('[data-tip]').forEach(function(b){")
         .append("b.addEventListener('mousemove',function(e){t.innerHTML=b.getAttribute('data-tip');t.style.display='block';t.style.left=(e.clientX+12)+'px';t.style.top=(e.clientY+12)+'px'});")
         .append("b.addEventListener('mouseleave',function(){t.style.display='none'})});</script></div></body></html>");
        return h.toString();
    }

    static void fila(StringBuilder h, Map<String, Object> r) {
        boolean falla = "falla".equals(Json.s(r, "tipo"));
        h.append("<tr><td>").append(esc(r.get("algoritmo"))).append("</td><td>").append(r.get("nodos")).append("</td><td>")
         .append(fmt(Json.d(r, "carga"))).append("</td><td>").append(fmt(Json.d(r, "completadas"))).append("</td><td>")
         .append(fmt(Json.d(r, "segundos"))).append("</td><td>").append(fmt(Json.d(r, "tps"))).append("</td><td>")
         .append(fmt(Json.d(r, "lat_media_ms"))).append("</td><td>").append(fmt(Json.d(r, "p50_ms"))).append("</td><td>")
         .append(fmt(Json.d(r, "p95_ms"))).append("</td><td>").append(fmt(Json.d(r, "p99_ms"))).append("</td><td>")
         .append(fmt(Json.d(r, "msgs_por_tx"))).append("</td><td>").append(fmt(Json.d(r, "kb_por_tx"))).append("</td><td>")
         .append(Json.b(r, "consistente") ? "si" : "NO").append("</td><td>");
        if (falla) h.append(esc(r.get("nota")));
        else h.append(Json.b(r, "cortado") ? fmt(Json.d(r, "prediccion_seg")) + " (cortado)" : "-");
        h.append("</td></tr>");
    }

    static Map<String, Object> buscar(List<Map<String, Object>> l, String alg, long carga) {
        for (Map<String, Object> r : l) if (alg.equals(Json.s(r, "algoritmo")) && Json.l(r, "carga") == carga) return r;
        return null;
    }
}
