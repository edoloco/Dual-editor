# DUAL Editor — guía para IAs (y personas) que trabajan en este repositorio

Responde y comenta siempre **en español** (el dueño escribe en español, a menudo desde el teléfono).
Actualiza este archivo con cada cambio que mueva piezas.

## Qué es

Editor de **video** para Android (inspirado en VideoPad), repartido en **dos teléfonos que funcionan como uno**
(sistema ChronOS), hermano de DUAL Motion y DUAL Draw. La marca VideoPad **no aparece en la interfaz**.

| Papel | Qué muestra |
|---|---|
| **Principal** (`view`, arriba) | Visor (vista previa), barra de reproducción, barra de avance, pestañas **Medios** / **Propiedades**, Exportar. Es el **dueño del proyecto**: ahí están los archivos. |
| **Extendido** (`edit`, abajo) | La **mesa de edición**: herramientas + **línea de tiempo**. Pide órdenes al principal. |
| **Un solo teléfono** (`solo`, parado) | Visor, reproducción, pestañas, herramientas y línea de tiempo, de arriba a abajo. |

## Reglas que no se rompen

1. **Paquete `cl.dualeditor`**: no cambiarlo (los teléfonos perderían la app y su trabajo).
2. **Java, sin AndroidX ni librerías externas.** `minSdk 28`, `targetSdk 34`, AGP 8.5.2.
3. **Cada envío a `main` compila y publica** `DualEditor.apk` en Releases (`.github/workflows/build.yml`).
   Antes de subir: `git fetch` + `rebase` sobre `main`. Cambios solo en `.md` no publican.
4. `app/debug.keystore` es la llave fija (la misma de ChronOS / DUAL Motion) para instalar encima.
5. Textos para el usuario en español de Chile, cortos. Comentarios del código en español.

## Mapa del código (`app/src/main/java/cl/dualeditor/`)

- `EditorActivity` — elige el papel (pref `role`, prefs "de"), arma las pantallas, mensajes, reproducción,
  biblioteca, propiedades, menús de clip y de pista, guardar/abrir, exportar.
- `Proj` — el proyecto: `media` (biblioteca: video `v`, imagen `i`, audio `a`; el archivo se queda donde está,
  con permiso persistente de lectura por `uri`), `tracks` (de arriba a abajo: texto `t`, video `v`, audio `a`) y
  sus `clips` (`at`, `in`, `len` en ms; posición `x,y` 0..1, tamaño `s`, giro `r`, opacidad `o`; color `br, ct,
  sa`, efecto `fx` (Comp.EFFECTS), movimiento de cámara `kb` (Comp.MOTIONS); transición de entrada `tr, td` (Comp.TRANSITIONS); fundidos `fi, fo`; volumen `v`; texto `tx, ts, tc, tb`).
  Órdenes `apply({op…})` con deshacer (cada paso guarda el JSON entero; 100 pasos):
  `media {m}`, `mediaDel {id}`, `add {tr, c}`, `set {id, …campos, tr?, rip?}` (rip: corre lo que sigue en la pista si el clip se alarga o acorta), `del {id}`, `rdel {id}` (borra y
  cierra el hueco), `split {id, t, nid}`, `dup {id, nid}`, `trackAdd {k, at, id}`, `trackSet {i, hide, mute,
  vol, name}`, `trackDel {i}`, `trackMove {i, to}`, `cfg {w, h, fps, name}`, `new`, `load {doc}`, `undo`, `redo`.
  Los ids nuevos (`nid`, `c.id`) los pone quien pide la orden, para que los dos teléfonos queden iguales.
- `Media` — importar (GIF animado: `Proj.Media.gif`, `dur` = una vuelta, se lee con `android.graphics.Movie` y
  `Comp.gifTex` sube el cuadro que toca a una textura; el clip lo repite en bucle). También MediaMetadataRetriever: duración, tamaño ya girado, si tiene sonido), tira de miniaturas
  (`files/miniaturas/ID.jpg`, `tn` cuadros de 72 px de alto, uno por ~1 s, máx. 40), picos de sonido
  (`files/picos/ID.bin`, un byte cada 50 ms), y su viaje al extendido (`deThumb`, `dePeaks`): la mesa nunca
  recibe el video, solo miniaturas y picos.
- `Audio` — como `Sounds` de DUAL Motion: PCM 16 bits estéreo 44,1 kHz por medio (`files/pcm/ID.pcm`, memoria
  mapeada), mezcla con volumen y fundidos (`Plan` + `mix`), `Player` (la imagen sigue a lo que ya sonó) y `Scrub`
  (sonido al mover el cabezal).
- `VReader` — un video hacia una textura OES: MediaExtractor + MediaCodec con salida a SurfaceTexture.
  `frameAt(us, budget)` avanza decodificando (salta cuadros pasados sin mostrarlos, retiene el siguiente) o
  busca el cuadro clave anterior si hay que ir atrás o > 2 s adelante.
- `Comp` — el compositor OpenGL ES 2: pistas de abajo hacia arriba; cada clip con su matriz (posición, tamaño
  ajustado al cuadro × `s`, giro), opacidad, matriz de color (saturación/BN/sepia, contraste, brillo) y
  17 transiciones de entrada (`Comp.TRANSITIONS`: disolver, fundido a negro/blanco, barridos con `glScissor`,
  deslizar/empujar con desplazamiento, zoom, círculo/persianas/reloj con máscara en el sombreador `uMask`; el clip
  anterior de la pista "sigue un poco más" detrás), 11 efectos (`Comp.EFFECTS`: BN, sepia, negativo, desenfoque,
  pixelado, viñeta, póster, espejo, tonos fríos/cálidos, antiguo; sombreador `uFx`) y movimiento de cámara tipo
  Ken Burns (`Comp.MOTIONS`, recortado al cuadro del clip). Botones ✨ Transiciones y 🎨 Efectos en la mesa, en
  Medios y en el menú del clip; "usar la de este clip en toda la pista". Imágenes y textos son texturas 2D (texto dibujado a Bitmap, `Comp.textBitmap`).
- `Engine` — hilo de la vista previa: dibuja en la TextureView del visor; en pausa el cuadro exacto, al
  reproducir sigue a `Audio.Player` (o al reloj si no hay sonido).
- `Export` — MP4: el mismo `Comp` dibuja en la superficie del codificador H.264 con `eglPresentationTimeANDROID`
  (i / fps), AAC con la mezcla; queda en Películas › DUAL Editor. Tamaño par, ≤ 1920 por lado.
- `Egl` — contexto EGL (con superficie pbuffer para trabajar sin pantalla). Sin `eglTerminate`: la vista
  previa y la exportación comparten la pantalla EGL.
- `TimelineView` — línea de tiempo dibujada a mano (ajuste automático: el video entero ocupa todo el ancho, como la barra de avance del principal, para que aguja y barra coincidan; se apaga con zoom a mano y vuelve con ⤢): regla (arrastrar = mover el cabezal), filas por pista con
  ojo/parlante, clips con miniaturas o forma de onda, fundidos (líneas diagonales), transición (moño). Tocar =
  elegir, arrastrar = mover (también a otra pista del mismo tipo), manillas = recortar, mantener = menú del clip,
  imán (bordes, cabezal, 0), dos dedos = zoom.
- `Net`, `LinkService`, `Updater`, `Crash`, `Ui` — iguales a DUAL Motion (puertos 47840/47841, anuncio
  "DUALEDITOR"; actualiza desde Releases de `edoloco/Dual-editor`).

## Sincronía

- El **principal es dueño**: aplica cada orden y la reenvía `{t:"de", o}`; el extendido aplica las mismas.
- El extendido pide con `{t:"deReq", o}`. Al conectarse, el principal manda `deFull {doc}`, todas las
  miniaturas/picos y `deState`.
- `deState {ms, sel, sc}` (cabezal y clip elegido) va en los dos sentidos. Reproducir: solo en el principal (ahí
  están el video y el sonido); manda `dePlay {on, ms}` y `deTick {ms}` cada 100 ms. El extendido pide con
  `deCmd {c: play | pick | text | props | export}`.
- Mesa visible: `deShow` / `deHide` / `deVis` como en DUAL Motion.

## Guardar

- Guardado automático del dueño en `files/actual.json` (0,8 s después de cada cambio).
- Archivo del proyecto `.dve` (JSON; los medios van por referencia, no adentro): Guardar / Guardar como /
  Abrir con el selector de Android; si tiene archivo, se guarda solo 6 s después del último cambio.
  Si un medio ya no se puede leer, el visor avisa "Faltan N archivo(s)".

## Pendiente (ideas para las próximas versiones)

Velocidad de clips (cámara lenta / rápida), voz en off grabada en la app, recortar/encuadrar (crop), Ken Burns
en fotos, más transiciones, títulos animados, copiar el proyecto con sus medios dentro, vista previa de un
efecto mientras se mueve la barra.
