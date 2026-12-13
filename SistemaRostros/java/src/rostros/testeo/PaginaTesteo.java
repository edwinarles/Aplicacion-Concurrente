package rostros.testeo;

/** Pagina del monitor del servidor de testeo (HTML + JS sin librerias; consulta /api/estado). */
final class PaginaTesteo {
    private PaginaTesteo() {}

    static String html(String nombre, int camaras) {
        StringBuilder tiles = new StringBuilder();
        for (int i = 0; i < camaras; i++)
            tiles.append("<div class='cam'><img src='/camara/").append(i).append(".mjpg' alt='camara ").append(i + 1)
                 .append("'><div class='info' id='c").append(i).append("'>conectando...</div></div>");
        return "<!DOCTYPE html><html lang='es'><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'>"
            + "<title>Servidor de testeo " + nombre + "</title><style>"
            + ":root{--bg:#0f1115;--card:#181b22;--borde:#272b35;--txt:#e8eaf0;--sub:#9aa1b0;--acento:#ffbe00;--ok:#2fbf71;--mal:#e5484d}"
            + "*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--txt);font-family:system-ui,Segoe UI,Arial,sans-serif}"
            + "header{padding:16px 22px;border-bottom:1px solid var(--borde);display:flex;gap:18px;align-items:baseline;flex-wrap:wrap}"
            + "h1{font-size:19px;margin:0}.sub{color:var(--sub);font-size:13px}"
            + "main{display:grid;grid-template-columns:1fr 340px;gap:18px;padding:18px 22px}@media(max-width:900px){main{grid-template-columns:1fr}}"
            + ".camaras{display:grid;grid-template-columns:repeat(auto-fill,minmax(230px,1fr));gap:14px}"
            + ".cam{background:var(--card);border:1px solid var(--borde);border-radius:10px;overflow:hidden}"
            + ".cam img{width:100%;display:block;aspect-ratio:9/16;object-fit:contain;background:#000}"
            + ".info{padding:8px 10px;font-size:12px;color:var(--sub);line-height:1.5}.info b{color:var(--txt)}"
            + "aside{background:var(--card);border:1px solid var(--borde);border-radius:10px;padding:12px 14px;align-self:start}"
            + "aside h2{font-size:14px;margin:0 0 8px}.ev{border-top:1px solid var(--borde);padding:7px 0;font-size:13px}"
            + ".ev .p{color:var(--acento);font-weight:600}.ev .e{color:var(--sub);font-size:12px}.ok{color:var(--ok)}.mal{color:var(--mal)}"
            + "</style></head><body><header><h1>Servidor de testeo &middot; " + nombre + "</h1><span class='sub' id='res'></span></header>"
            + "<main><section class='camaras'>" + tiles + "</section><aside><h2>Detecciones enviadas al consenso</h2><div id='ev'></div></aside></main>"
            + "<script>"
            + "function h(s){return String(s).replace(/[&<>]/g,function(c){return {'&':'&amp;','<':'&lt;','>':'&gt;'}[c]})}"
            + "function f(ms){var d=new Date(ms);return d.toLocaleDateString()+' '+d.toLocaleTimeString()}"
            + "async function tick(){try{var r=await fetch('/api/estado');var e=await r.json();"
            + "document.getElementById('res').textContent='modelo v'+e.modelo+' · enviados '+e.enviados+' · confirmados '+e.confirmados+' · fallidos '+e.fallidos+' · lider del consenso: nodo '+e.lider;"
            + "e.camaras.forEach(function(c,i){var el=document.getElementById('c'+i);if(el)el.innerHTML='<b>'+h(c.id)+'</b> '+(c.conectada?'<span class=ok>en linea</span>':'<span class=mal>sin senal</span>')"
            + "+'<br>'+c.fps+' cuadros/s procesados · '+c.ms+' ms/cuadro<br>detecciones: '+c.detecciones+' '+h(c.ultimas)});"
            + "document.getElementById('ev').innerHTML=e.recientes.map(function(x){return '<div class=ev><span class=p>'+h(x.personas.join(', '))+'</span> · '+h(x.camara)"
            + "+'<div class=e>'+f(x.ts)+' · '+h(x.estado)+'</div></div>'}).join('')||'<div class=sub>sin detecciones aun</div>'}catch(err){}}"
            + "tick();setInterval(tick,1000);</script></body></html>";
    }
}
