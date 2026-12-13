# Arquitectura y protocolos

## 1. Arquitectura general

```mermaid
flowchart LR
  subgraph ENT["Servidor de Entrenamiento (Java)"]
    C["Coordinador :5000<br/>dataset · normalización · promedio de pesos<br/>modelos/modelo_vN.bin"]
    W1["Trabajador 1<br/>(hilos)"]
    W2["Trabajador 2<br/>(hilos)"]
    C <-- "EXTRAER / NORMA / EPOCA" --> W1
    C <-- "socket TCP" --> W2
  end
  subgraph CAM["Cámaras IP (MJPEG/HTTP)"]
    K1["cam1 :8101"]
    K2["cam2 :8102"]
    K3["camN :810N"]
  end
  subgraph TES["Servidor(es) de Testeo (Java)"]
    T["por cámara: hilo lector + hilo de proceso<br/>Viola-Jones → LBP → red neuronal<br/>capturas/*.jpg · monitor :8090"]
  end
  subgraph CON["Módulo de Consenso (workers n)"]
    N1["Nodo 1 Java"]
    N2["Nodo 2 Java"]
    N3["Nodo 3 Java"]
    N4["Nodo 4 Python"]
    N5["Nodo 5 Python"]
    N1 --- N2 --- N3 --- N4 --- N5 --- N1
  end
  V["Cliente Vigilante web :8080<br/>(PC y celular)"]
  CO["Consola<br/>(registros uno por uno)"]
  K1 & K2 & K3 -- "MJPEG por socket" --> T
  C -- "MODELO_INFO / MODELO_GET" --> T
  T -- "SUBMIT (DETECCION)" --> CON
  V -- "LISTAR / IMG / ESTADO / SUBMIT" --> CON
  CO -- "SUBMIT (MANUAL)" --> CON
```

Cada nodo de consenso tiene la misma estructura interna, la del diagrama del enunciado:

```mermaid
flowchart LR
  CL["Cliente<br/>(testeo / vigilante)"] -- "mensaje SUBMIT" --> MC
  subgraph NODO["Nodo (worker)"]
    MC["Módulo de consenso<br/>(Raft | Multi-Paxos | PBFT | Narwhal-Bullshark)<br/>hilo único de eventos"]
    LOG["Log replicado<br/>(persistido en disco)"]
    AP["Hilo aplicador"]
    ME["Máquina de estado<br/>registro de rostros + imágenes<br/>hash SHA-256 encadenado"]
    MC --> LOG --> AP --> ME
  end
  MC <-- "mensajes entre pares (TCP)" --> OTROS["otros nodos"]
  ME -- "OK {pos}" --> CL
```

### Hilos de cada nodo

| Hilo | Función |
|---|---|
| Aceptador | Acepta conexiones. El primer mensaje indica si es un par (`PEER`) o un cliente. |
| Lector, uno por conexión | Parsea el JSON en paralelo y encola el evento. |
| Bucle de eventos, **único** | Ejecuta el motor de consenso. Al ser un solo hilo no hay condiciones de carrera sobre el log y el registro no se corrompe. |
| Aplicador | Aplica los comandos decididos a la máquina de estado, guarda las imágenes y responde a los clientes. |
| Emisor, uno por par | Tiene su propia cola y envía por lotes, así el motor nunca se bloquea por la red. |

### Formato de mensajes

Todos los componentes hablan **JSON, un mensaje por línea, sobre TCP**. Los nodos Java y Python usan exactamente los mismos mensajes. En los algoritmos bizantinos (PBFT y Narwhal) cada mensaje entre pares lleva un sello HMAC-SHA256 del emisor.

## 2. Protocolo cliente ↔ clúster

```mermaid
sequenceDiagram
  participant T as Servidor de testeo
  participant S as Seguidor
  participant L as Líder
  participant F as Otros nodos
  T->>S: SUBMIT {req, rid, cmd}
  S-->>T: REDIRECT {lider: L}
  T->>L: SUBMIT {req, rid, cmd}
  L->>F: (protocolo de consenso)
  F-->>L: confirmación de la mayoría
  L->>L: aplicar a la máquina de estado
  L-->>T: OK {req, rid, pos}
  Note over T: si no hay respuesta en 3 s prueba otro nodo<br/>con el mismo rid (los duplicados se descartan)
```

| Mensaje | Respuesta |
|---|---|
| `SUBMIT {req, rid, cmd}` | `OK {pos}`, `REDIRECT {lider, dir}` o `ERR` |
| `LISTAR {desde, max}` | `REGISTROS {items, aplicados, hash}` |
| `IMG {nombre}` | `IMG {b64}` |
| `ESTADO` | `{rol, lider, termino, commit, aplicados, hash, pares}` |

## 3. Raft

Es el que usa el registro. Los nodos pueden ser Java o Python.

```mermaid
sequenceDiagram
  participant A as Nodo A (candidato)
  participant B as Nodo B
  participant C as Nodo C
  Note over A: vence el plazo de elección (400-800 ms)
  A->>B: RV {term, cand, li, lt}
  A->>C: RV {term, cand, li, lt}
  B-->>A: RVR {term, ok:true}
  Note over A: mayoría → LÍDER (agrega una entrada vacía)
  loop cada 5 ms con datos o cada 100 ms como latido
    A->>B: AE {term, pi, pt, e:[{t,c:[cmds]}], lc}
    A->>C: AE {...}
    B-->>A: AER {ok, m}
    C-->>A: AER {ok, m}
    Note over A: m replicado en la mayoría → commit → aplicar
  end
```

- **Persistencia:** `raft-estado.txt` guarda el término y el voto, y `raft-log.jsonl` guarda el log. Un nodo reiniciado recupera su log y el líder le reenvía lo que falta.
- **Retroceso rápido:** cuando hay conflicto, el seguidor devuelve en `h` el primer índice del término en conflicto.
- **Lotes:** cada entrada lleva hasta 1000 comandos.

## 4. Multi-Paxos (CFT)

```mermaid
sequenceDiagram
  participant P as Proponente (futuro líder)
  participant A1 as Aceptador 1
  participant A2 as Aceptador 2
  Note over P: no hay latido del líder → boleta b = ronda·100 + id
  P->>A1: PREP {b, d}
  P->>A2: PREP {b, d}
  A1-->>P: PROM {b, acc:[valores aceptados desde la ranura d]}
  Note over P: mayoría → re-propone el valor de mayor boleta en cada ranura y rellena huecos con no-op
  loop por cada lote de comandos
    P->>A1: ACC {b, s, c, lc}
    P->>A2: ACC {b, s, c, lc}
    A1-->>P: ACD {b, s}
    Note over P: mayoría de ACD → ranura s elegida
  end
  P->>A1: HB {b, lc} (latido y commit)
  A2->>P: CU {d} (si le faltan ranuras)
  P-->>A2: DEC {l:[{s,c}]}
```

## 5. PBFT (BFT, n = 3f+1)

```mermaid
sequenceDiagram
  participant Cl as Cliente
  participant P0 as Primario (vista v)
  participant R1 as Réplica 1
  participant R2 as Réplica 2
  participant R3 as Réplica 3
  Cl->>P0: SUBMIT
  Cl->>R1: SUBMIT
  Cl->>R2: SUBMIT
  Cl->>R3: SUBMIT
  P0->>R1: PP {v, s, d, lote}
  P0->>R2: PP
  P0->>R3: PP
  R1->>P0: P {v, s, d}
  R1->>R2: P
  R1->>R3: P
  Note over R1,R3: "preparado" = PP + 2f prepares iguales
  R1->>P0: C {v, s, d}
  R1->>R2: C
  R1->>R3: C
  Note over P0,R3: "comprometido" = 2f+1 commits → ejecutar en orden de s
  P0-->>Cl: OK {pos}
  R1-->>Cl: OK {pos}
  Note over Cl: acepta con f+1 respuestas iguales
```

- **Checkpoint:** cada 64 secuencias se envía `CK {s, h}`. Con 2f+1 iguales el checkpoint queda estable y se descartan los certificados viejos.
- **Cambio de vista:** si hay peticiones pendientes y no hay progreso en 2,5 s, cada réplica envía `VC {v+1, ck, P}`. El nuevo primario junta 2f+1 y envía `NV {v+1, O}`, con los lotes preparados re-propuestos y no-op en los huecos.
- **Transferencia de estado** (réplicas atrasadas o reiniciadas): la réplica envía `SQ {desde}` y recibe `SR {l, v}`. Cada secuencia se acepta solo si f+1 réplicas reportan el mismo digest.
- **Modo `--bizantino`:** el nodo envía digests y checkpoints falsos. Los demás lo descartan y el clúster sigue funcionando.

## 6. Narwhal + Bullshark (DAG, n = 3f+1)

```mermaid
sequenceDiagram
  participant A as Nodo A
  participant B as Nodo B
  participant C as Nodo C
  participant D as Nodo D
  Note over A: ronda r: tiene 2f+1 certificados de r-1
  A->>B: HDR {a, r, c:lote, p:[certificados r-1], d}
  A->>C: HDR
  A->>D: HDR
  B-->>A: VOTE {d}
  C-->>A: VOTE {d}
  Note over A: 2f+1 votos → certificado de disponibilidad
  A->>B: CERT {d, a, r, v:[votantes]}
  A->>C: CERT
  A->>D: CERT
  Note over A,D: Bullshark: el líder de la ronda par r se compromete si f+1 vértices<br/>de r+1 lo referencian. Se entrega su historia causal en orden (ronda, autor).
  D->>A: FQ {l:[digests faltantes]}
  A-->>D: FR {l:[vértices certificados]}
```

El orden total sale del DAG sin mensajes extra de votación: todos los nodos honestos interpretan el mismo DAG y obtienen el mismo orden.

## 7. Protocolo de entrenamiento distribuido

```mermaid
sequenceDiagram
  participant C as Coordinador :5000
  participant W1 as Trabajador 1
  participant W2 as Trabajador 2
  W1->>C: HOLA {nombre, hilos}
  W2->>C: HOLA {nombre, hilos}
  C->>W1: EXTRAER {fotos de la partición 1, aumentos}
  C->>W2: EXTRAER {fotos de la partición 2, aumentos}
  W1-->>C: EXTRAIDO {n, suma, suma², validación}
  W2-->>C: EXTRAIDO {...}
  Note over C: media y desviación globales a partir de las sumas parciales
  C->>W1: NORMA {media, desv}
  C->>W2: NORMA {media, desv}
  loop cada época
    C->>W1: EPOCA {pesos, lr, ...}
    C->>W2: EPOCA {pesos, lr, ...}
    W1-->>C: PESOS {pesos', n1, pérdida}
    W2-->>C: PESOS {pesos'', n2, pérdida}
    Note over C: pesos = (n1·pesos' + n2·pesos'') / (n1+n2) y evalúa en validación
  end
  Note over C: guarda modelos/modelo_vN.bin
```

Si un trabajador cae, el coordinador re-extrae su partición en un trabajador local y continúa.

## 8. Registro de una detección

```mermaid
sequenceDiagram
  participant K as Cámara IP
  participant T as Servidor de testeo
  participant R as Clúster Raft
  participant V as Vigilante
  K->>T: cuadro JPEG (flujo MJPEG)
  T->>T: Viola-Jones → LBP → red neuronal
  T->>T: guarda capturas/camX/fecha_personas.jpg
  T->>R: SUBMIT DETECCION {personas, cajas, img, rostros, ts, camara}
  R-->>T: OK {pos}
  loop cada 1 s
    V->>R: LISTAR {desde}
    R-->>V: REGISTROS {items}
    V->>R: IMG {nombre}
  end
```
