# Sistema distribuido de reconocimiento de rostros con consenso

**CC4P1 Programación Concurrente y Distribuida – Final 2026-II**

Es un sistema distribuido que hace lo siguiente:

1. **Entrena** una red neuronal de reconocimiento facial de forma secuencial, paralela o distribuida.
2. **Consume** el modelo en un servidor de testeo que vigila *c* cámaras IP.
3. **Registra** cada rostro reconocido (foto, fecha, hora y cámara) en un registro replicado con **consenso tolerante a fallos**.
4. **Muestra** el registro en un **cliente vigilante web**, que también se ve en el celular.

También compara cuatro algoritmos de consenso con métricas:

| Grupo | Algoritmo elegido |
|---|---|
| Requerido para el registro | **Raft** |
| Líder clásico (CFT) | **Multi-Paxos** |
| Bizantino (BFT) | **PBFT** |
| Basado en DAG | **Narwhal + Bullshark** |

Todo está escrito **solo con las librerías estándar** de cada lenguaje y **solo con sockets**. No usa frameworks, websockets, socket.io, colas de mensajes, OpenCV ni librerías de IA.

| Lenguaje | Módulos |
|---|---|
| **LP1: Java (8 o superior)** | Entrenamiento de IA, detector de rostros, servidor de testeo, cámaras, nodos de consenso (los 4 algoritmos), vigilante web y benchmark |
| **LP2: Python 3 (solo stdlib)** | Nodo Raft completo e interoperable: se mezcla en el **mismo clúster** que los nodos Java y llega al mismo estado (mismo hash) |

> La arquitectura y los diagramas de protocolo están en [docs/ARQUITECTURA.md](docs/ARQUITECTURA.md).

---

## 1. Estructura

```
SistemaRostros/
├── java/src/rostros/
│   ├── comun/          Json, Conexion (sockets por líneas), ServidorHttp (HTTP sobre ServerSocket), Util
│   ├── vision/         DetectorHaar (Viola-Jones desde cero), LBP, Modelo (red neuronal), Reconocedor, Imagen
│   ├── entrenamiento/  ServidorEntrenamiento (coordinador), TrabajadorEntrenamiento, Trabajo, AgregarPersona
│   ├── camara/         ServidorVideo (cámaras IP simuladas, MJPEG), LectorMjpeg (cliente de cámara IP)
│   ├── testeo/         ServidorTesteo (reconocimiento en c cámaras + monitor web)
│   ├── consenso/       Nodo, Transporte, MaquinaEstado, ClienteConsenso, Consola
│   │   ├── raft/       MotorRaft
│   │   ├── paxos/      MotorMultiPaxos
│   │   ├── pbft/       MotorPbft
│   │   └── dag/        MotorNarwhalBullshark
│   ├── vigilante/      ServidorVigilante + vigilante.html (cliente web / móvil)
│   └── benchmark/      Benchmark + Reporte (comparación con métricas)
├── python/nodo_raft.py Nodo Raft en Python (LP2)
├── config/             cluster_raft.txt, cluster_paxos.txt, cluster_pbft.txt (IP y puerto de cada nodo)
├── modelos/            haarcascade_frontalface_default.xml + modelos entrenados (modelo_vN.bin)
├── datos/dataset/      una carpeta por persona con sus fotos  (datos/prueba: fotos no usadas en el entrenamiento)
├── scripts/            .bat (Windows) y .sh (Linux/macOS)
├── android/            app Android del vigilante (Java + Android SDK, sin Gradle)
├── informe/            fuentes Typst del informe y la presentación (en inglés) + gráficos
├── entrega/            Informe.pdf, Presentacion.pdf y VigilanteRostros.apk
└── docs/ARQUITECTURA.md
```

## 2. Requisitos

- **Java 8 o superior** (JDK, para compilar). Se probó con Java 17.
- **Python 3.6 o superior** (solo para los nodos Python).
- No necesita internet ni nada instalado aparte.

Compilar:

```bat
scripts\compilar.bat        (Windows)
sh scripts/compilar.sh      (Linux / macOS)
```

## 3. Demo rápida en un solo equipo

```bat
scripts\compilar.bat
scripts\iniciar_todo.bat
```

Eso levanta, cada componente en su propia ventana (las ventanas de los nodos son sus **monitores**):

1. Los **nodos del clúster Raft**: nodos 1, 2 y 3 en Java y nodos 4 y 5 en Python.
2. El **servidor de entrenamiento** (puerto 5000). Si no hay modelo, entrena uno.
3. El **servidor de video** con 3 cámaras IP simuladas (puertos 8101 a 8103).
4. El **servidor de testeo**, con su monitor en <http://localhost:8090>.
5. El **cliente vigilante**: <http://localhost:8080>. Desde el celular, en la misma red: `http://IP-del-PC:8080`.

En Linux, `sh scripts/iniciar_todo.sh` hace lo mismo, con los monitores en `logs/*.log`.

### Probar la tolerancia a fallos

- Cierre la ventana del **nodo líder**. Los demás eligen un líder nuevo en menos de un segundo; puede ser un nodo Python. El testeo y el vigilante siguen funcionando y el panel del vigilante muestra el nodo como caído.
- Vuelva a abrir el nodo (`scripts\nodo.bat 2`). Se recupera de su log en disco, se pone al día y vuelve a tener el **mismo hash** que el resto.
- Detenga uno de los servidores de testeo: los demás siguen registrando en el mismo clúster.

### Ingresar registros uno por uno

- Desde la consola: `scripts\consola.bat`. Cada texto que escriba se replica y aparece en el **monitor de cada worker**.
- Desde el vigilante web: botón **«+ Registro manual»**.

## 4. Servidor de entrenamiento

```bat
scripts\entrenamiento.bat secuencial                 (1 hilo)
scripts\entrenamiento.bat paralelo                   (un hilo por núcleo)
scripts\entrenamiento.bat distribuido --trabajadores 2
scripts\trabajador.bat 192.168.1.10:5000 pc2         (en cada PC trabajador)
```

**Cómo funciona:**

- **Dataset:** `datos/dataset/<Persona>/*.jpg|png|pgm|bmp`. El número de personas *n* es el número de carpetas. El repositorio trae el dataset público **AT&T/ORL (40 personas)** como `Persona_01` a `Persona_40`. Agreguen carpetas con fotos del grupo para aumentar *n*.
- **Pipeline:** detección Viola-Jones → alineación a 64×64 → ecualización → descriptor LBP uniforme (8×8 celdas × 59 = 3776 valores) → red neuronal con 256 neuronas ocultas (ReLU y dropout) y salida softmax. Si la confianza es menor a 0,55, el rostro se marca como «Desconocido».
- **Paralelo y distribuido:** las fotos se reparten de forma estratificada entre los trabajadores. Cada uno extrae los descriptores de su partición con varios hilos y, en cada época, entrena sobre su partición. El coordinador **promedia los pesos** ponderando por tamaño de partición, y la normalización se calcula con sumas parciales. Si un trabajador cae, su partición pasa a un trabajador local y el entrenamiento continúa.
- **Persistencia:** cada versión se guarda en `modelos/modelo_vN.bin` y queda registrada en `modelos/historial.jsonl`. El servidor la sirve por socket (`MODELO_INFO` y `MODELO_GET`), y cada servidor de testeo guarda una copia local para seguir funcionando si el servidor de entrenamiento cae.
- **Personas nuevas:**
  ```bat
  scripts\agregar_persona.bat Ana --carpeta fotos\ana
  scripts\agregar_persona.bat Ana --camara http://192.168.1.20:8080/video    (toma 20 fotos de la cámara)
  ```
  Con `--camara` solo se toman cuadros donde hay **un único rostro confiable** que ocupa al menos el 20 % de la imagen, y se guarda el **cuadro completo** (el servidor de entrenamiento localiza el rostro por su cuenta y así se puede revisar cada foto a simple vista; `--recortar` guarda solo el recorte de la cara). Si la imagen del celular llega girada, el detector no ve la cara: en *IP Webcam* use **Orientación = vertical** (`portrait`).
  El servidor reentrena y los servidores de testeo cargan el modelo nuevo **en caliente** (revisan cada 15 s).

Resultados medidos con 40 personas (2 fotos de validación por persona, nunca vistas en el entrenamiento):

| Modo | Tiempo total | Precisión en validación |
|---|---|---|
| Secuencial (1 hilo) | 71,3 s | 92,5 % |
| Paralelo (8 trabajadores) | 13,8 s (**5,2× más rápido**) | 95,0 % |
| Distribuido (2 trabajadores por socket, uno cae a mitad) | 45,8 s | 92,5 % |

## 5. Cámaras IP y videos

El servidor de testeo lee **MJPEG por HTTP con sockets**, el formato que entregan las cámaras IP y apps de celular como *IP Webcam* (Android) o *iVCam*. Se necesitan como mínimo 3 cámaras:

```bat
scripts\testeo.bat --nombre testeo1 --entrenamiento 192.168.1.10:5000 ^
   --camara cam1=http://192.168.1.21:8080/video ^
   --camara cam2=http://192.168.1.22:8080/video ^
   --camara cam3=http://192.168.1.23:8080/video
```

El detector solo encuentra caras **derechas**. Si la imagen de una cámara llega acostada o de cabeza (pasa con los celulares según cómo se sostengan), agregue el giro al nombre de la cámara: `--camara cel@auto=http://...` prueba 0°, 90°, 180° y 270° cuando no ve ningún rostro y se queda con el giro donde aparece uno; `cel@90=`, `cel@180=` o `cel@270=` fijan el giro (sentido horario). `agregar_persona` acepta lo mismo con `--rotar auto`.

Para usar **videos verticales de un minuto aproximadamente**, conviértalos una vez a MJPEG con cualquier conversor, por ejemplo con ffmpeg:
`ffmpeg -i video1.mp4 -vf fps=10,scale=480:-2 -q:v 5 -f mjpeg videos/v1.mjpeg`. Luego emítalos como cámaras IP:

```bat
scripts\video.bat --camara cam1=mjpeg:videos\v1.mjpeg --camara cam2=mjpeg:videos\v2.mjpeg --camara cam3=carpeta:videos\fotos3
```

Sin argumentos, `video.bat` genera 3 cámaras **sintéticas**: personas de `datos/prueba` (fotos no usadas en el entrenamiento) que entran y caminan frente a la cámara.

Cada cámara tiene un hilo lector y un hilo de procesamiento, y siempre se procesa el **cuadro más reciente** (los atrasados se descartan). Así el sistema escala con *c* cámaras. Se pueden levantar varios servidores de testeo en distintas PCs, todos contra el mismo clúster.

## 6. Clúster de consenso

`config/cluster_raft.txt` define los nodos:

```
# id  host           puerto  lenguaje
1     192.168.1.10   9001    java
2     192.168.1.11   9002    java
3     192.168.1.12   9003    java
4     192.168.1.13   9004    python
5     192.168.1.14   9005    python
```

Cada PC inicia el nodo con su id: `scripts\nodo.bat 1` o `python python/nodo_raft.py --id 4 --cluster config/cluster_raft.txt`.

Para usar otro algoritmo en el sistema real:

```bat
scripts\iniciar_cluster.bat pbft
scripts\testeo.bat --algoritmo pbft --cluster config\cluster_pbft.txt
scripts\vigilante.bat --algoritmo pbft --cluster config\cluster_pbft.txt
```

Para ver la tolerancia bizantina, inicie un nodo PBFT o Narwhal con `--bizantino`. Ese nodo envía digests y firmas falsas, y el clúster sigue funcionando. Ejemplo: `scripts\nodo.bat 4 pbft config\cluster_pbft.txt --bizantino`.

**Verificar el consenso:** cada nodo aplica los mismos comandos en el mismo orden y calcula un **hash SHA-256 encadenado** del estado. Ese hash aparece en el monitor de cada nodo, en `:estado` de la consola y en el panel del vigilante. Si todos los nodos, Java y Python, muestran el mismo hash, el consenso está verificado.

## 7. Comparación de algoritmos (benchmark)

```bat
scripts\benchmark.bat --cargas 1000,10000,100000,1000000 --limite-min 10
```

- Levanta clústeres reales sobre TCP y mide, por algoritmo y carga: **rendimiento** (tx/s), **latencia** (media, p50, p95 y p99), **mensajes y KB por transacción** y **consistencia final** (mismo hash).
- Si una carga pasa de 10 minutos, se detiene y se informa el **tiempo total predicho**.
- También hace una **prueba de caída del líder o primario** a un tercio de la carga.
- Resultados en `resultados/benchmark.html`, con gráficos, y en `benchmark.csv` y `benchmark.json`.

## 8. Despliegue en LAN y WiFi con dos sistemas operativos

1. Copie la carpeta a cada PC y compile en cada una con `compilar.bat` o `compilar.sh`. El código es el mismo en Windows y en Linux.
2. Edite `config/cluster_*.txt` con las IP reales y use **la misma copia** del archivo en todas las PCs.
3. Abra en el firewall los puertos que use: 9001-9005 (nodos), 5000 (entrenamiento), 8101+ (cámaras), 8090 (testeo) y 8080 (vigilante).
4. Orden de inicio, como pide el enunciado:
   1. Nodos (workers).
   2. Servidor de video, servidor de entrenamiento (y sus trabajadores) y servidor de testeo.
   3. Clientes (vigilante y consola).

   Una distribución posible: SO1 = Windows con nodos 1-3 (Java) más el entrenamiento; SO2 = Linux con nodos 4-5 (Python), un trabajador de entrenamiento y el vigilante.

## 9. App Android (vigilante en el celular)

`entrega/VigilanteRostros.apk` (21 KB, Android 5.0 o superior) muestra el cliente vigilante en el celular.

1. Copie el APK al celular e instálelo (Android pedirá permitir «instalar apps de origen desconocido»).
2. En la PC corra el sistema (`scripts\iniciar_todo.bat`) o al menos el vigilante (`scripts\vigilante.bat`) y abra el puerto 8080 en el firewall.
3. Conecte el celular a la **misma red WiFi** que la PC, abra la app y escriba la IP de la PC (`ipconfig`), por ejemplo `192.168.1.10:8080`, o pulse **«Buscar en la red WiFi»**: la app prueba cada IP de la subred con un socket y lista los vigilantes que encuentra.
4. La app recuerda el servidor y se reconecta sola. El botón Atrás vuelve a la pantalla de conexión.

Para recompilarla solo se necesita el Android SDK (build-tools y una plataforma) y el JDK, sin Gradle ni Android Studio: `scripts\compilar_apk.bat` (usa `ANDROID_HOME` o `%LOCALAPPDATA%\Android\Sdk`). En el emulador de Android Studio la PC es `10.0.2.2:8080`.

## 10. Informe y presentación

`entrega/Informe.pdf` y `entrega/Presentacion.pdf` (en inglés) se generan con [Typst](https://typst.app) desde `informe/`:

```bat
python informe\graficos.py        (gráficos a partir de resultados/benchmark.csv; requiere matplotlib)
typst compile --root . informe/informe.typ entrega/Informe.pdf
typst compile --root . informe/presentacion.typ entrega/Presentacion.pdf
```

Los nombres de los integrantes se editan al inicio de `informe/informe.typ` y `informe/presentacion.typ`.

## 11. Mapeo de requisitos del enunciado

| Requisito | Dónde se cumple |
|---|---|
| Un algoritmo de cada grupo (CFT, BFT, DAG) | `consenso/paxos`, `consenso/pbft`, `consenso/dag` |
| Raft para el registro de testeo | `consenso/raft/MotorRaft.java` + `python/nodo_raft.py` |
| Entrenamiento secuencial y paralelo distribuido | `ServidorEntrenamiento --modo secuencial\|paralelo\|distribuido` |
| Persistencia y accesibilidad de modelos | `modelos/modelo_vN.bin`, `MODELO_GET`, caché en cada servidor de testeo |
| Incluir personas nuevas | `AgregarPersona` (`AGREGAR_PERSONA`), con reentrenamiento y recarga en caliente |
| *n* personas | 40 (AT&T) más las que agregue el grupo |
| Cámara enésima: identifica, guarda imagen en archivo y registra | `ServidorTesteo` → `capturas/<cam>/*.jpg` + registro replicado |
| Escalabilidad con *c* cámaras (mínimo 3) | Un hilo por cámara, se procesa el último cuadro, semáforo de CPU y varios servidores de testeo |
| Vigilante web y móvil (foto, fecha, hora, cámara) | `vigilante/` (diseño adaptable a celular) y app Android `entrega/VigilanteRostros.apk` |
| Si un nodo falla, los demás siguen | Elección de líder (Raft/Paxos), cambio de vista (PBFT), DAG con 2f+1 (Narwhal), failover del cliente |
| Comparación con métricas y cargas 10³ a 10⁶ con corte a los 10 min | `benchmark/` |
| LP1 y LP2 en el mismo clúster | Java y Python, mismo protocolo y mismo hash |
| Solo sockets, sin frameworks | `Socket`/`ServerSocket` en Java y `socket` en Python; HTTP y MJPEG implementados a mano |
| Hilos para desempeño y para evitar corrupción de registros | Un bucle de eventos de un solo hilo por nodo, más hilos lector, emisor y aplicador; escritura atómica de archivos |
| Ingresar registros uno por uno y verlos en los monitores | `Consola` y «Registro manual» → `[REGISTRO MANUAL #n]` en cada nodo |
| Sin dependencia de contenedores | Solo Java y Python |
| Despliegue local sin internet | Sí |
