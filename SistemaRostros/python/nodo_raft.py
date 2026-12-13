#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Nodo Raft en Python (LP2) - interoperable con los nodos Java del mismo cluster.

Solo usa la libreria estandar (socket, threading, json, hashlib). Habla exactamente el
mismo protocolo que rostros.consenso.Nodo + MotorRaft (Java):
  - conexiones TCP, un mensaje JSON por linea
  - handshake entre pares: {"t":"PEER","id":N}
  - Raft: RV / RVR / AE / AER
  - clientes: SUBMIT / LISTAR / IMG / ESTADO
La maquina de estado (registro de rostros) y su hash SHA-256 en cadena son identicos a los de
Java, de modo que todos los nodos del cluster, en cualquier lenguaje, muestran el mismo hash.

Uso:
  python nodo_raft.py --id 4 --cluster ../config/cluster_raft.txt [--datos ../datos/nodos]
"""
import argparse
import base64
import hashlib
import json
import os
import queue
import random
import socket
import sys
import threading
import time
from collections import OrderedDict

CAPACIDAD_DEDUP = 200000
HEARTBEAT = 0.100
ELECCION_MIN, ELECCION_MAX = 0.400, 0.800
REINTENTO = 0.400
MAX_ENTRADAS = 32
LOTE = 1000
TICK = 0.005

_lock_log = threading.Lock()


def log(msg):
    with _lock_log:
        print(time.strftime("%H:%M:%S") + " " + msg, flush=True)


def fecha(ms):
    return time.strftime("%d/%m/%Y %H:%M:%S", time.localtime(ms / 1000.0))


def jdump(o):
    return json.dumps(o, ensure_ascii=False, separators=(",", ":"))


def nombre_seguro(s):
    r = "".join(c if (c.isalnum() or c in "_-.") else "_" for c in (s or "x"))
    r = r.lstrip(".")
    return r or "x"


# ---------------------------------------------------------------- maquina de estado
class MaquinaEstado:
    """Registro replicado de detecciones (identico a rostros.consenso.MaquinaEstado)."""

    def __init__(self, directorio, monitor=True):
        self.dir_img = os.path.join(directorio, "imagenes") if directorio else None
        if self.dir_img:
            os.makedirs(self.dir_img, exist_ok=True)
        self.monitor = monitor
        self.hash = bytes(32)
        self.aplicados = 0
        self.registros = []
        self.vistos = OrderedDict()
        self.lock = threading.Lock()

    def aplicar(self, cmd):
        with self.lock:
            self.aplicados += 1
            self.hash = hashlib.sha256(self.hash + cmd.encode("utf-8")).digest()
            try:
                c = json.loads(cmd)
                if not isinstance(c, dict):
                    return None, self.aplicados
            except ValueError:
                return None, self.aplicados
            rid = c.get("rid")
            if rid is not None:
                rid = str(rid)
                if rid in self.vistos:
                    return rid, self.vistos[rid]
                self.vistos[rid] = self.aplicados
                if len(self.vistos) > CAPACIDAD_DEDUP:
                    self.vistos.popitem(last=False)
            op = c.get("op")
            if op == "BENCH":
                return rid, self.aplicados
            r = OrderedDict(pos=self.aplicados, rid=rid, op=op, ts=c.get("ts"))
            if op == "DETECCION":
                base = nombre_seguro(rid)
                for k in ("camara", "servidor", "personas", "cajas", "conf", "ancho", "alto"):
                    r[k] = c.get(k)
                if c.get("img") is not None:
                    self._guardar(base + "_cuadro.jpg", c["img"])
                    r["img"] = base + "_cuadro.jpg"
                rostros = []
                for k, b in enumerate(c.get("rostros") or []):
                    nom = "%s_rostro%d.jpg" % (base, k)
                    self._guardar(nom, b)
                    rostros.append(nom)
                r["rostros"] = rostros
                if self.monitor:
                    log("[REGISTRO #%d] %s | camara=%s | %s | servidor=%s" % (
                        self.aplicados, fecha(c.get("ts") or 0), c.get("camara"), c.get("personas"), c.get("servidor")))
            elif op == "MANUAL":
                for k in ("texto", "autor", "camara", "personas"):
                    r[k] = c.get(k)
                if self.monitor:
                    log("[REGISTRO MANUAL #%d] %s | autor=%s | %s" % (
                        self.aplicados, fecha(c.get("ts") or 0), c.get("autor"), c.get("texto")))
            else:
                return rid, self.aplicados
            self.registros.append(r)
            return rid, self.aplicados

    def _guardar(self, nombre, b64):
        if not self.dir_img:
            return
        try:
            ruta = os.path.join(self.dir_img, nombre)
            with open(ruta + ".tmp", "wb") as f:
                f.write(base64.b64decode(b64))
            os.replace(ruta + ".tmp", ruta)
        except Exception as e:  # noqa
            log("no se pudo guardar imagen %s: %s" % (nombre, e))

    def listar(self, desde, maximo):
        with self.lock:
            lo, hi = 0, len(self.registros)
            while lo < hi:
                mid = (lo + hi) // 2
                if self.registros[mid]["pos"] <= desde:
                    lo = mid + 1
                else:
                    hi = mid
            return self.registros[lo:lo + maximo]

    def imagen(self, nombre):
        if not self.dir_img:
            return None
        ruta = os.path.join(self.dir_img, nombre_seguro(nombre))
        if not os.path.exists(ruta):
            return None
        with open(ruta, "rb") as f:
            return f.read()

    def posicion_de(self, rid):
        with self.lock:
            return self.vistos.get(rid)

    def hash_hex(self):
        with self.lock:
            return self.hash[:8].hex()


# ---------------------------------------------------------------- conexion por lineas
class Conexion:
    def __init__(self, sock):
        self.sock = sock
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        self.archivo = sock.makefile("rb", buffering=1 << 16)
        self.lock = threading.Lock()
        self.cerrada = False

    def enviar(self, obj):
        datos = (jdump(obj) + "\n").encode("utf-8")
        with self.lock:
            self.sock.sendall(datos)

    def leer_linea(self):
        l = self.archivo.readline()
        if not l:
            return None
        return l.decode("utf-8").rstrip("\r\n")

    def cerrar(self):
        self.cerrada = True
        try:
            self.sock.close()
        except OSError:
            pass


# ---------------------------------------------------------------- nodo Raft
class NodoRaft:
    SEGUIDOR, CANDIDATO, LIDER = 0, 1, 2
    ROLES = ("SEGUIDOR", "CANDIDATO", "LIDER")

    def __init__(self, mi_id, cluster, dir_datos, persistir=True, monitor=True):
        self.id = mi_id
        self.cluster = cluster                       # id -> (host, puerto, lenguaje)
        self.ids = sorted(cluster.keys())
        self.pares = [i for i in self.ids if i != mi_id]
        self.n = len(self.ids)
        self.mayoria = self.n // 2 + 1
        self.dir = os.path.join(dir_datos, "raft-%d" % mi_id)
        os.makedirs(self.dir, exist_ok=True)
        self.persistir = persistir
        self.monitor = monitor
        self.maquina = MaquinaEstado(self.dir if persistir else None, monitor)
        self.eventos = queue.Queue()
        self.por_aplicar = queue.Queue()
        self.pendientes_cli = {}                     # rid -> [(conexion, req)]
        self.lock_pend = threading.Lock()
        self.colas = {p: queue.Queue(maxsize=200000) for p in self.pares}
        self.conectado = {p: False for p in self.pares}
        # estado Raft
        self.term = 0
        self.votado = -1
        self.log_ = []                               # [(term, [cmds])]
        self.commit = 0
        self.aplicado = 0
        self.rol = self.SEGUIDOR
        self.lider = -1
        self.plazo = 0
        self.siguiente, self.replicado, self.en_vuelo, self.ultimo_envio = {}, {}, {}, {}
        self.votos = set()
        self.pendientes = []
        self.estado_cache = {}
        self.f_log = None
        self.cargar()
        self.reiniciar_plazo()

    # ------------------------------------------------ persistencia
    def ruta(self, nombre):
        return os.path.join(self.dir, nombre)

    def cargar(self):
        if not self.persistir:
            return
        if os.path.exists(self.ruta("raft-estado.txt")):
            with open(self.ruta("raft-estado.txt"), encoding="utf-8") as f:
                p = f.read().split()
                if len(p) >= 2:
                    self.term, self.votado = int(p[0]), int(p[1])
        if os.path.exists(self.ruta("raft-log.jsonl")):
            with open(self.ruta("raft-log.jsonl"), "rb") as f:
                datos = f.read().decode("utf-8")
            lineas = datos.split("\n")
            if not datos.endswith("\n"):
                lineas = lineas[:-1]              # ultima linea cortada por una caida
            for l in lineas:
                if l.strip():
                    e = json.loads(l)
                    self.log_.append((e["t"], e["c"]))
        if self.log_ or self.term:
            self.info("recuperado de disco: termino=%d entradas=%d" % (self.term, len(self.log_)))

    def guardar_estado(self):
        if not self.persistir:
            return
        tmp = self.ruta("raft-estado.txt.tmp")
        with open(tmp, "w", encoding="utf-8") as f:
            f.write("%d %d\n" % (self.term, self.votado))
        os.replace(tmp, self.ruta("raft-estado.txt"))

    def agregar(self, term, cmds):
        self.log_.append((term, cmds))
        if self.persistir:
            if self.f_log is None:
                self.f_log = open(self.ruta("raft-log.jsonl"), "a", encoding="utf-8")
            self.f_log.write(jdump({"t": term, "c": cmds}) + "\n")

    def vaciar_log(self):
        if self.f_log:
            self.f_log.flush()

    def reescribir_log(self):
        if not self.persistir:
            return
        if self.f_log:
            self.f_log.close()
            self.f_log = None
        tmp = self.ruta("raft-log.jsonl.tmp")
        with open(tmp, "w", encoding="utf-8") as f:
            for t, c in self.log_:
                f.write(jdump({"t": t, "c": c}) + "\n")
        os.replace(tmp, self.ruta("raft-log.jsonl"))

    # ------------------------------------------------ utilidades Raft
    def info(self, msg):
        if self.monitor:
            log("[nodo %d/raft-python] %s" % (self.id, msg))

    def ultimo(self):
        return len(self.log_)

    def termino_en(self, i):
        return 0 if i <= 0 or i > len(self.log_) else self.log_[i - 1][0]

    def reiniciar_plazo(self):
        self.plazo = time.time() + random.uniform(ELECCION_MIN, ELECCION_MAX)

    def enviar(self, a, m):
        if not self.conectado.get(a):
            return
        try:
            self.colas[a].put_nowait(jdump(m))
        except queue.Full:
            pass

    def difundir(self, m):
        l = jdump(m)
        for p in self.pares:
            if self.conectado.get(p):
                try:
                    self.colas[p].put_nowait(l)
                except queue.Full:
                    pass

    def bajar(self, nuevo):
        if nuevo > self.term:
            self.term, self.votado = nuevo, -1
            self.guardar_estado()
        if self.rol != self.SEGUIDOR:
            self.info("paso a SEGUIDOR (termino %d)" % self.term)
        self.rol = self.SEGUIDOR
        self.pendientes = []
        self.reiniciar_plazo()

    # ------------------------------------------------ tick
    def al_tick(self, ahora):
        if self.rol == self.LIDER:
            while self.pendientes:
                lote, self.pendientes = self.pendientes[:LOTE], self.pendientes[LOTE:]
                self.agregar(self.term, lote)
            self.vaciar_log()
            for p in self.pares:
                self.replicar(p, ahora)
            self.avanzar_commit()
        elif ahora >= self.plazo:
            self.iniciar_eleccion()

    def iniciar_eleccion(self):
        self.term += 1
        self.rol = self.CANDIDATO
        self.votado = self.id
        self.lider = -1
        self.guardar_estado()
        self.votos = {self.id}
        self.reiniciar_plazo()
        self.info("inicia eleccion, termino %d" % self.term)
        self.difundir({"t": "RV", "term": self.term, "cand": self.id, "li": self.ultimo(),
                       "lt": self.termino_en(self.ultimo())})
        if len(self.votos) >= self.mayoria:
            self.ser_lider()

    def ser_lider(self):
        self.rol = self.LIDER
        self.lider = self.id
        self.info("*** ES LIDER (termino %d) ***" % self.term)
        for p in self.pares:
            self.siguiente[p] = self.ultimo() + 1
            self.replicado[p] = 0
            self.en_vuelo[p] = 0
            self.ultimo_envio[p] = 0
        self.agregar(self.term, [])
        self.vaciar_log()
        ahora = time.time()
        for p in self.pares:
            self.replicar(p, ahora)
        self.avanzar_commit()

    def replicar(self, p, ahora):
        sig = self.siguiente[p]
        hay_nuevas = sig <= self.ultimo()
        if self.en_vuelo[p] and ahora - self.en_vuelo[p] < REINTENTO:
            return
        if not hay_nuevas and ahora - self.ultimo_envio[p] < HEARTBEAT:
            return
        pi = sig - 1
        e = [{"t": t, "c": c} for (t, c) in self.log_[pi:pi + MAX_ENTRADAS]]
        self.enviar(p, {"t": "AE", "term": self.term, "lider": self.id, "pi": pi, "pt": self.termino_en(pi),
                        "e": e, "lc": self.commit})
        self.en_vuelo[p] = ahora
        self.ultimo_envio[p] = ahora

    def avanzar_commit(self):
        m = sorted([self.ultimo()] + [self.replicado[p] for p in self.pares])
        n = m[self.n - self.mayoria]
        if n > self.commit and self.termino_en(n) == self.term:
            self.commit = n
            self.aplicar()

    def aplicar(self):
        while self.aplicado < self.commit:
            self.aplicado += 1
            cmds = self.log_[self.aplicado - 1][1]
            if cmds:
                self.por_aplicar.put(cmds)

    # ------------------------------------------------ mensajes Raft
    def al_mensaje(self, de, m):
        t = m.get("t")
        mt = m.get("term", 0)
        if mt > self.term:
            self.bajar(mt)
        if t == "AE":
            self.al_append(de, m, mt)
        elif t == "AER":
            self.al_append_resp(de, m, mt)
        elif t == "RV":
            li, lt, cand = m["li"], m["lt"], m["cand"]
            actualizado = lt > self.termino_en(self.ultimo()) or (lt == self.termino_en(self.ultimo()) and li >= self.ultimo())
            ok = mt == self.term and self.votado in (-1, cand) and actualizado
            if ok:
                self.votado = cand
                self.guardar_estado()
                self.reiniciar_plazo()
            self.enviar(de, {"t": "RVR", "term": self.term, "ok": ok})
        elif t == "RVR":
            if self.rol == self.CANDIDATO and mt == self.term and m.get("ok"):
                self.votos.add(de)
                if len(self.votos) >= self.mayoria:
                    self.ser_lider()

    def al_append(self, de, m, mt):
        if mt < self.term:
            self.enviar(de, {"t": "AER", "term": self.term, "ok": False, "m": 0, "h": 0})
            return
        if self.rol != self.SEGUIDOR:
            self.bajar(mt)
        if self.lider != de:
            self.lider = de
            self.info("lider actual: nodo %d (termino %d)" % (de, self.term))
        self.reiniciar_plazo()
        pi, pt = m["pi"], m["pt"]
        if pi > self.ultimo() or self.termino_en(pi) != pt:
            if pi > self.ultimo():
                h = self.ultimo() + 1
            else:
                tc = self.termino_en(pi)
                h = pi
                while h > 1 and self.termino_en(h - 1) == tc:
                    h -= 1
            self.enviar(de, {"t": "AER", "term": self.term, "ok": False, "m": 0, "h": h})
            return
        idx = pi
        truncado = False
        for en in m["e"]:
            idx += 1
            if idx <= self.ultimo():
                if self.termino_en(idx) == en["t"]:
                    continue
                del self.log_[idx - 1:]
                truncado = True
            if truncado:
                self.log_.append((en["t"], en["c"]))
            else:
                self.agregar(en["t"], en["c"])
        if truncado:
            self.reescribir_log()
        self.vaciar_log()
        lc = m["lc"]
        if lc > self.commit:
            self.commit = min(lc, idx)
            self.aplicar()
        self.enviar(de, {"t": "AER", "term": self.term, "ok": True, "m": idx, "h": 0})

    def al_append_resp(self, de, m, mt):
        if self.rol != self.LIDER or mt != self.term or de not in self.siguiente:
            return
        self.en_vuelo[de] = 0
        if m.get("ok"):
            if m["m"] > self.replicado[de]:
                self.replicado[de] = m["m"]
            self.siguiente[de] = self.replicado[de] + 1
            self.avanzar_commit()
        else:
            self.siguiente[de] = max(1, min(m.get("h", 1), self.siguiente[de] - 1))
        self.replicar(de, time.time())

    def al_solicitud(self, con, req, rid, cmd):
        if self.rol == self.LIDER:
            self.pendientes.append(cmd)
        elif self.lider >= 0 and self.lider != self.id:
            self.quitar_espera(rid, con, req)
            h, p, _ = self.cluster[self.lider]
            self.responder(con, {"t": "REDIRECT", "req": req, "lider": self.lider, "dir": "%s:%d" % (h, p)})
        else:
            self.quitar_espera(rid, con, req)
            self.responder(con, {"t": "ERR", "req": req, "msg": "sin lider (eleccion en curso)"})

    # ------------------------------------------------ hilos
    def bucle(self):
        proximo = 0
        proximo_aviso = time.time() + 5
        while True:
            espera = max(0.0, proximo - time.time())
            try:
                ev = self.eventos.get(timeout=espera)
                ev()
                for _ in range(2000):
                    try:
                        self.eventos.get_nowait()()
                    except queue.Empty:
                        break
            except queue.Empty:
                pass
            except Exception as e:  # noqa
                log("error en evento: %r" % e)
            ahora = time.time()
            if ahora >= proximo:
                self.al_tick(ahora)
                proximo = ahora + TICK
                self.estado_cache = OrderedDict(
                    rol=self.ROLES[self.rol], lider=self.lider, termino=self.term, log=self.ultimo(), commit=self.commit,
                    id=self.id, algoritmo="raft", lenguaje="python", aplicados=self.maquina.aplicados,
                    registros=len(self.maquina.registros), hash=self.maquina.hash_hex(),
                    pares="%d/%d" % (sum(1 for p in self.pares if self.conectado[p]), len(self.pares)))
                if self.monitor and ahora >= proximo_aviso:
                    proximo_aviso = ahora + 5
                    self.info("estado " + jdump(self.estado_cache))

    def aplicador(self):
        while True:
            cmds = self.por_aplicar.get()
            for cmd in cmds:
                rid, pos = self.maquina.aplicar(cmd)
                if rid is None:
                    continue
                with self.lock_pend:
                    esperas = self.pendientes_cli.pop(rid, [])
                for con, req in esperas:
                    self.responder(con, {"t": "OK", "req": req, "rid": rid, "pos": pos, "nodo": self.id})

    def emisor(self, p):
        host, puerto, _ = self.cluster[p]
        espera = 0.1
        while True:
            s = None
            try:
                s = socket.create_connection((host, puerto), timeout=1.0)
                s.settimeout(None)
                s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                s.sendall((jdump({"t": "PEER", "id": self.id}) + "\n").encode("utf-8"))
                self.conectado[p] = True
                espera = 0.1
                while True:
                    try:
                        l = self.colas[p].get(timeout=0.2)
                    except queue.Empty:
                        continue
                    partes = [l]
                    while len(partes) < 512:
                        try:
                            partes.append(self.colas[p].get_nowait())
                        except queue.Empty:
                            break
                    s.sendall(("\n".join(partes) + "\n").encode("utf-8"))
            except OSError:
                pass
            finally:
                if self.conectado[p]:
                    with self.colas[p].mutex:
                        self.colas[p].queue.clear()
                self.conectado[p] = False
                if s:
                    try:
                        s.close()
                    except OSError:
                        pass
            time.sleep(espera)
            espera = min(1.0, espera * 2)

    def responder(self, con, m):
        try:
            con.enviar(m)
        except OSError:
            con.cerrar()

    def quitar_espera(self, rid, con, req):
        with self.lock_pend:
            l = self.pendientes_cli.get(rid)
            if l:
                l[:] = [x for x in l if not (x[0] is con and x[1] == req)]
                if not l:
                    del self.pendientes_cli[rid]

    def atender(self, sock):
        con = Conexion(sock)
        try:
            primera = con.leer_linea()
            if primera is None:
                return
            m = json.loads(primera)
            if m.get("t") == "PEER":
                de = int(m["id"])
                while True:
                    l = con.leer_linea()
                    if l is None:
                        break
                    if l.startswith("S"):          # sello HMAC (no se usa en Raft)
                        l = l[33:]
                    msg = json.loads(l)
                    self.eventos.put(lambda de=de, msg=msg: self.al_mensaje(de, msg))
            else:
                self.cliente(con, m)
                while True:
                    l = con.leer_linea()
                    if l is None:
                        break
                    self.cliente(con, json.loads(l))
        except (OSError, ValueError):
            pass
        finally:
            con.cerrar()

    def cliente(self, con, m):
        t = m.get("t")
        req = m.get("req", 0)
        if t == "SUBMIT":
            rid, cmd = m.get("rid"), m.get("cmd")
            if rid is None or cmd is None:
                self.responder(con, {"t": "ERR", "req": req, "msg": "falta rid/cmd"})
                return
            with self.lock_pend:
                self.pendientes_cli.setdefault(rid, []).append((con, req))
            ya = self.maquina.posicion_de(rid)
            if ya is not None:
                self.quitar_espera(rid, con, req)
                self.responder(con, {"t": "OK", "req": req, "rid": rid, "pos": ya, "nodo": self.id})
                return
            self.eventos.put(lambda: self.al_solicitud(con, req, rid, cmd))
        elif t == "LISTAR":
            self.responder(con, {"t": "REGISTROS", "req": req, "nodo": self.id,
                                 "items": self.maquina.listar(m.get("desde", 0), m.get("max", 200)),
                                 "aplicados": self.maquina.aplicados, "hash": self.maquina.hash_hex()})
        elif t == "IMG":
            b = self.maquina.imagen(m.get("nombre"))
            self.responder(con, {"t": "IMG", "req": req, "b64": base64.b64encode(b).decode("ascii") if b else None})
        elif t == "ESTADO":
            e = OrderedDict(self.estado_cache)
            e["t"] = "ESTADO"
            e["req"] = req
            self.responder(con, e)
        else:
            self.responder(con, {"t": "ERR", "req": req, "msg": "tipo desconocido: %s" % t})

    def iniciar(self):
        host, puerto, _ = self.cluster[self.id]
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind(("0.0.0.0", puerto))
        srv.listen(128)
        for p in self.pares:
            threading.Thread(target=self.emisor, args=(p,), daemon=True).start()
        threading.Thread(target=self.bucle, daemon=True).start()
        threading.Thread(target=self.aplicador, daemon=True).start()
        self.info("escuchando en %s:%d (n=%d, raft, python %s)" % (host, puerto, self.n, sys.version.split()[0]))
        while True:
            s, _ = srv.accept()
            threading.Thread(target=self.atender, args=(s,), daemon=True).start()


def cargar_cluster(ruta):
    c = {}
    with open(ruta, encoding="utf-8") as f:
        for l in f:
            l = l.strip()
            if not l or l.startswith("#"):
                continue
            p = l.split()
            c[int(p[0])] = (p[1], int(p[2]), p[3] if len(p) > 3 else "java")
    return c


def main():
    ap = argparse.ArgumentParser(description="Nodo Raft (Python) interoperable con los nodos Java")
    ap.add_argument("--id", type=int, required=True)
    ap.add_argument("--cluster", required=True)
    ap.add_argument("--datos", default=os.path.join("datos", "nodos"))
    ap.add_argument("--sin-persistencia", action="store_true")
    ap.add_argument("--silencioso", action="store_true")
    a = ap.parse_args()
    nodo = NodoRaft(a.id, cargar_cluster(a.cluster), a.datos, not a.sin_persistencia, not a.silencioso)
    try:
        nodo.iniciar()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
