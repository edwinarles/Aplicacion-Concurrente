package rostros.movil;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Cliente movil del sistema de reconocimiento de rostros.
 *
 * Muestra el Cliente Vigilante web (ServidorVigilante, puerto 8080) dentro de un WebView.
 * La pantalla de conexion permite escribir la IP del PC o buscarlo en la red WiFi:
 * se prueba cada IP de la subred con un Socket y se pide GET /api/cluster.
 * Solo usa el SDK de Android (sin AndroidX ni librerias externas).
 */
public class MainActivity extends Activity {

    private static final int BG = Color.parseColor("#0F1115");
    private static final int CARD = Color.parseColor("#171A21");
    private static final int BORDE = Color.parseColor("#2A2F3A");
    private static final int TXT = Color.parseColor("#E9EBF1");
    private static final int SUB = Color.parseColor("#9AA1B0");
    private static final int ACENTO = Color.parseColor("#FFBE00");
    private static final int AZUL = Color.parseColor("#4C9BFF");
    private static final int MAL = Color.parseColor("#E5484D");
    private static final int OK = Color.parseColor("#2FBF71");

    private static final Pattern ALGORITMO = Pattern.compile("\"algoritmo\"\\s*:\\s*\"([^\"]*)\"");

    private FrameLayout raiz;
    private ScrollView pantallaConexion;
    private FrameLayout pantallaVisor;
    private WebView web;
    private ProgressBar carga;

    private EditText campoDireccion;
    private TextView estado;
    private LinearLayout listaEncontrados;
    private Button botonBuscar;

    private SharedPreferences prefs;
    private volatile ExecutorService escaneo;
    private String direccionActual;

    // ------------------------------------------------------------------ ciclo de vida

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        prefs = getSharedPreferences("vigilante", MODE_PRIVATE);

        raiz = new FrameLayout(this);
        raiz.setBackgroundColor(BG);
        pantallaConexion = crearPantallaConexion();
        pantallaVisor = crearPantallaVisor();
        raiz.addView(pantallaConexion, new FrameLayout.LayoutParams(-1, -1));
        raiz.addView(pantallaVisor, new FrameLayout.LayoutParams(-1, -1));
        setContentView(raiz);
        mostrarConexion(null);

        String ultima = prefs.getString("direccion", "");
        campoDireccion.setText(ultima);
        if (!ultima.isEmpty()) conectar(ultima);
    }

    @Override
    public void onBackPressed() {
        // El vigilante es una sola pagina: Atras siempre vuelve a la pantalla de conexion
        if (pantallaVisor.getVisibility() == View.VISIBLE) {
            mostrarConexion(null);
            mensaje("Desconectado de " + direccionActual + ". Toque Conectar para volver.", SUB);
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        detenerEscaneo();
        web.destroy();
        super.onDestroy();
    }

    // ------------------------------------------------------------------ interfaz

    private ScrollView crearPantallaConexion() {
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(22), dp(36), dp(22), dp(24));
        sv.addView(col, new ViewGroup.LayoutParams(-1, -2));

        TextView titulo = texto("Vigilante de rostros", 24, TXT, true);
        col.addView(titulo);
        TextView sub = texto("Cliente móvil del sistema distribuido de reconocimiento facial con consenso (CC4P1).", 14, SUB, false);
        sub.setPadding(0, dp(6), 0, dp(26));
        col.addView(sub);

        col.addView(texto("Dirección del cliente vigilante (PC)", 13, SUB, true));
        campoDireccion = new EditText(this);
        campoDireccion.setHint("192.168.1.10:8080");
        campoDireccion.setHintTextColor(Color.parseColor("#5D6472"));
        campoDireccion.setTextColor(TXT);
        campoDireccion.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        campoDireccion.setSingleLine(true);
        campoDireccion.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        campoDireccion.setImeOptions(EditorInfo.IME_ACTION_GO);
        campoDireccion.setBackground(caja(CARD, BORDE));
        campoDireccion.setPadding(dp(14), dp(12), dp(14), dp(12));
        campoDireccion.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            public boolean onEditorAction(TextView v, int id, android.view.KeyEvent e) {
                conectar(campoDireccion.getText().toString());
                return true;
            }
        });
        LinearLayout.LayoutParams lpCampo = new LinearLayout.LayoutParams(-1, -2);
        lpCampo.topMargin = dp(8);
        col.addView(campoDireccion, lpCampo);

        Button conectar = boton("Conectar", AZUL, Color.WHITE);
        conectar.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { conectar(campoDireccion.getText().toString()); }
        });
        col.addView(conectar, margenArriba(dp(14)));

        botonBuscar = boton("Buscar en la red WiFi", CARD, TXT);
        botonBuscar.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (escaneo != null) detenerEscaneo(); else buscarEnRed();
            }
        });
        col.addView(botonBuscar, margenArriba(dp(10)));

        estado = texto("", 14, SUB, false);
        estado.setPadding(0, dp(16), 0, dp(6));
        col.addView(estado);

        listaEncontrados = new LinearLayout(this);
        listaEncontrados.setOrientation(LinearLayout.VERTICAL);
        col.addView(listaEncontrados);

        TextView ayuda = texto(
                "Cómo usar\n"
                + "1. En la PC inicie el sistema (scripts\\iniciar_todo.bat) o solo el vigilante (scripts\\vigilante.bat).\n"
                + "2. Conecte el celular a la misma red WiFi que la PC.\n"
                + "3. Abra el puerto 8080 en el firewall de la PC.\n"
                + "4. Escriba la IP de la PC (ipconfig / ip addr) o pulse «Buscar en la red WiFi».\n"
                + "En el emulador de Android Studio la PC es 10.0.2.2:8080.\n"
                + "Use el botón Atrás para volver a esta pantalla.", 13, SUB, false);
        ayuda.setLineSpacing(dp(3), 1f);
        ayuda.setPadding(dp(14), dp(12), dp(14), dp(12));
        ayuda.setBackground(caja(CARD, BORDE));
        col.addView(ayuda, margenArriba(dp(22)));
        return sv;
    }

    private FrameLayout crearPantallaVisor() {
        FrameLayout f = new FrameLayout(this);
        web = new WebView(this);
        web.setBackgroundColor(BG);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        web.setWebChromeClient(new WebChromeClient());
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView v, String url) { carga.setVisibility(View.GONE); }

            @SuppressWarnings("deprecation")
            @Override
            public void onReceivedError(WebView v, int codigo, String descripcion, String url) {
                // Solo se llama para la pagina principal: el vigilante no responde
                mostrarConexion("No se pudo abrir " + url + "\n" + descripcion);
            }
        });
        f.addView(web, new FrameLayout.LayoutParams(-1, -1));
        carga = new ProgressBar(this);
        f.addView(carga, new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER));
        return f;
    }

    private void mostrarConexion(String error) {
        pantallaVisor.setVisibility(View.GONE);
        pantallaConexion.setVisibility(View.VISIBLE);
        web.stopLoading();
        web.loadUrl("about:blank");
        if (error != null) mensaje(error, MAL);
    }

    private void mostrarVisor(String direccion) {
        detenerEscaneo();
        ocultarTeclado();
        direccionActual = direccion;
        pantallaConexion.setVisibility(View.GONE);
        pantallaVisor.setVisibility(View.VISIBLE);
        carga.setVisibility(View.VISIBLE);
        web.loadUrl("http://" + direccion + "/");
    }

    // ------------------------------------------------------------------ conexion

    /** Normaliza "http://1.2.3.4:8080/" a "1.2.3.4:8080"; sin puerto usa 8080. */
    static String normalizar(String d) {
        d = d.trim();
        if (d.startsWith("http://")) d = d.substring(7);
        if (d.startsWith("https://")) d = d.substring(8);
        int barra = d.indexOf('/');
        if (barra >= 0) d = d.substring(0, barra);
        if (d.isEmpty()) return d;
        if (d.indexOf(':') < 0) d = d + ":8080";
        return d;
    }

    private void conectar(String entrada) {
        final String dir = normalizar(entrada);
        if (dir.isEmpty()) { mensaje("Escriba la IP del PC donde corre el vigilante, por ejemplo 192.168.1.10:8080", MAL); return; }
        campoDireccion.setText(dir);
        mensaje("Conectando con " + dir + " …", SUB);
        new Thread(new Runnable() {
            public void run() {
                int dosPuntos = dir.lastIndexOf(':');
                String host = dir.substring(0, dosPuntos);
                int puerto;
                try { puerto = Integer.parseInt(dir.substring(dosPuntos + 1)); } catch (NumberFormatException e) { puerto = 8080; }
                final String alg = sondear(host, puerto, 3000);
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (alg == null) {
                            mensaje("No responde un cliente vigilante en " + dir
                                    + ".\nRevise que la PC y el celular estén en la misma red y que el puerto esté abierto en el firewall.", MAL);
                        } else {
                            prefs.edit().putString("direccion", dir).apply();
                            mensaje("Conectado (" + alg + ")", OK);
                            mostrarVisor(dir);
                        }
                    }
                });
            }
        }).start();
    }

    /**
     * Abre un Socket al host, pide GET /api/cluster y verifica que sea el vigilante.
     * Devuelve el algoritmo de consenso del cluster o null si no responde.
     */
    static String sondear(String host, int puerto, int timeoutMs) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host, puerto), timeoutMs);
            s.setSoTimeout(Math.max(timeoutMs, 2500));
            OutputStream out = s.getOutputStream();
            out.write(("GET /api/cluster HTTP/1.0\r\nHost: " + host + "\r\nConnection: close\r\n\r\n").getBytes("UTF-8"));
            out.flush();
            InputStream in = s.getInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) > 0 && buf.size() < 65536) buf.write(b, 0, n);
            String r = buf.toString("UTF-8");
            if (!r.startsWith("HTTP/1.") || !r.contains(" 200")) return null;
            Matcher m = ALGORITMO.matcher(r);
            return m.find() ? m.group(1) : null;
        } catch (Exception e) {
            return null;
        } finally {
            try { s.close(); } catch (Exception ignorada) { }
        }
    }

    // ------------------------------------------------------------------ busqueda en la red

    /** IPv4 privadas del celular (WiFi, hotspot, ethernet). */
    static List<String> ipsLocales() {
        Set<String> ips = new LinkedHashSet<String>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) ips.add(a.getHostAddress());
                }
            }
        } catch (Exception ignorada) { }
        return new ArrayList<String>(ips);
    }

    private void buscarEnRed() {
        final List<String> propias = ipsLocales();
        if (propias.isEmpty()) { mensaje("El celular no tiene una IP de red local. Conéctese a la WiFi de la PC.", MAL); return; }
        String d = normalizar(campoDireccion.getText().toString());
        int p = 8080;
        if (!d.isEmpty()) {
            try { p = Integer.parseInt(d.substring(d.lastIndexOf(':') + 1)); } catch (NumberFormatException ignorada) { }
        }
        final int puerto = p;
        listaEncontrados.removeAllViews();
        botonBuscar.setText("Detener búsqueda");

        final ExecutorService pool = Executors.newFixedThreadPool(64);
        escaneo = pool;
        final List<String> objetivos = new ArrayList<String>();
        Set<String> prefijos = new LinkedHashSet<String>();
        for (String ip : propias) prefijos.add(ip.substring(0, ip.lastIndexOf('.') + 1));
        for (String pre : prefijos)
            for (int i = 1; i <= 254; i++) if (!propias.contains(pre + i)) objetivos.add(pre + i);
        // el propio celular tambien puede ser el servidor (pruebas)
        objetivos.add("127.0.0.1");

        final AtomicInteger hechos = new AtomicInteger();
        final AtomicInteger encontrados = new AtomicInteger();
        final int total = objetivos.size();
        mensaje("Buscando en " + prefijos + "x, puerto " + puerto + " …", SUB);
        for (final String host : objetivos) {
            pool.execute(new Runnable() {
                public void run() {
                    if (escaneo != pool) return;
                    final String alg = sondear(host, puerto, 400);
                    final int h = hechos.incrementAndGet();
                    if (alg != null) encontrados.incrementAndGet();
                    runOnUiThread(new Runnable() {
                        public void run() {
                            if (escaneo != pool) return;
                            if (alg != null) agregarEncontrado(host + ":" + puerto, alg);
                            if (h == total) {
                                escaneo = null;
                                botonBuscar.setText("Buscar en la red WiFi");
                                if (encontrados.get() == 0)
                                    mensaje("No se encontró ningún vigilante en el puerto " + puerto
                                            + ". ¿Está corriendo vigilante.bat y abierto el puerto en el firewall?", MAL);
                                else mensaje("Búsqueda terminada: toque un servidor para abrirlo.", OK);
                            } else if (h % 16 == 0 && encontrados.get() == 0) {
                                mensaje("Buscando … " + (h * 100 / total) + " %", SUB);
                            }
                        }
                    });
                }
            });
        }
        pool.shutdown();
    }

    private void detenerEscaneo() {
        ExecutorService e = escaneo;
        escaneo = null;
        if (e != null) {
            e.shutdownNow();
            try { e.awaitTermination(10, TimeUnit.MILLISECONDS); } catch (InterruptedException ignorada) { }
            botonBuscar.setText("Buscar en la red WiFi");
            mensaje("Búsqueda detenida.", SUB);
        }
    }

    private void agregarEncontrado(final String dir, String algoritmo) {
        Button b = boton(dir + "   ·   " + algoritmo.toUpperCase(), CARD, ACENTO);
        b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        b.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { campoDireccion.setText(dir); conectar(dir); }
        });
        listaEncontrados.addView(b, margenArriba(dp(8)));
    }

    // ------------------------------------------------------------------ utilidades de UI

    private void mensaje(String t, int color) {
        estado.setText(t);
        estado.setTextColor(color);
    }

    private TextView texto(String t, int sp, int color, boolean negrita) {
        TextView v = new TextView(this);
        v.setText(t);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        v.setTextColor(color);
        if (negrita) v.setTypeface(Typeface.DEFAULT_BOLD);
        return v;
    }

    private Button boton(String t, int fondo, int color) {
        Button b = new Button(this);
        b.setText(t);
        b.setAllCaps(false);
        b.setTextColor(color);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        b.setBackground(caja(fondo, fondo == CARD ? BORDE : fondo));
        b.setPadding(dp(16), dp(12), dp(16), dp(12));
        b.setStateListAnimator(null);
        return b;
    }

    private GradientDrawable caja(int fondo, int borde) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fondo);
        g.setCornerRadius(dp(10));
        g.setStroke(dp(1), borde);
        return g;
    }

    private LinearLayout.LayoutParams margenArriba(int m) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = m;
        return lp;
    }

    private void ocultarTeclado() {
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(campoDireccion.getWindowToken(), 0);
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }
}
